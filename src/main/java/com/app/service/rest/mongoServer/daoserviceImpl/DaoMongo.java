package com.app.service.rest.mongoServer.daoserviceImpl;

import com.app.service.rest.mongoServer.daoservice.DaoMongoService;
import com.app.service.rest.mongoServer.model.SavedGame;
import com.github.benmanes.caffeine.cache.Cache;
import com.google.gson.Gson;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.gridfs.GridFSBucket;
import com.mongodb.client.gridfs.GridFSBuckets;
import com.mongodb.client.gridfs.model.GridFSUploadOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.ReplaceOptions;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.CachePut;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

@Service
@Slf4j
@RequiredArgsConstructor
public class DaoMongo implements DaoMongoService {

    private static final String COLLECTION_SAVED_GAMES = "saved_games";
    private static final String COLLECTION_FS_FILES = "fs.files";
    private static final int GRIDFS_CHUNK_SIZE = 1048576; // 1 MB
    private static final List<String> TEMPLATE_SHOTS = List.of(
            "Player",
            "PlayerdeskTopSnapShotBest",
            "PlayerdeskTopSnapShot"
    );
    private final MongoDatabaseFactory mongoDatabaseFactory;
    private final CacheManager cacheManager;
    private final Gson gson = new Gson();
    private final Executor virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private MongoDatabase database;
    private GridFSBucket gridFSBucket;
    private MongoCollection<Document> savedGamesCollection;

    private Cache<String, SavedGame> savedGamesCache;
    private Cache<String, byte[]> playerImagesCache;
    private final Map<String, byte[]> templateImagesRam = new ConcurrentHashMap<>();

    @PostConstruct
    @SuppressWarnings("unchecked")
    public void init() {
        this.database = mongoDatabaseFactory.getMongoDatabase();
        this.gridFSBucket = GridFSBuckets.create(database);
        this.savedGamesCollection = database.getCollection(COLLECTION_SAVED_GAMES);

        // Создаем уникальный B-Tree индекс для исключения COLLSCAN при поиске и апсерте сохранений
        this.savedGamesCollection.createIndex(
                Indexes.ascending("name"),
                new IndexOptions().unique(true)
        );

        // Извлекаем нативные кэши Caffeine без прокси Spring Cache (исключаем Thread Pinning в Java 21)
        org.springframework.cache.Cache springSavedGames = cacheManager.getCache("saved_games");
        org.springframework.cache.Cache springPlayerImages = cacheManager.getCache("player_images");

        if (springSavedGames == null || springPlayerImages == null) {
            throw new IllegalStateException("Кэш-контуры saved_games или player_images не настроены в CacheManager");
        }

        this.savedGamesCache = (Cache<String, SavedGame>) springSavedGames.getNativeCache();
        this.playerImagesCache = (Cache<String, byte[]>) springPlayerImages.getNativeCache();

        // Прогреваем шаблонные картинки из classpath в RAM один раз при старте
        preloadTemplateImages();

        log.info("🎯 Инициализация MongoDB (БД: '{}'), GridFSBucket, B-Tree индекса и нативных кэшей Caffeine завершена",
                database.getName());
    }

    private void preloadTemplateImages() {
        for (String templateName : TEMPLATE_SHOTS) {
            String resourcePath = "static/mongoPrepareShots/" + templateName + ".jpg";
            ClassPathResource resource = new ClassPathResource(resourcePath);
            try (InputStream is = resource.getInputStream()) {
                templateImagesRam.put(templateName, is.readAllBytes());
            } catch (IOException e) {
                log.warn("⚠️ Не удалось предзагрузить шаблон {} из classpath: {}", resourcePath, e.getMessage());
            }
        }
    }

    @Override
    public boolean isSavedGamePresentInMongoDB(String fileName) {
        return savedGamesCollection.find(Filters.eq("name", fileName)).first() != null;
    }

    @Override
    public boolean isImageFilePresentInMongoDB(String fileName) {
        return database.getCollection(COLLECTION_FS_FILES)
                .find(Filters.eq("filename", fileName + ".jpg")).first() != null;
    }

    @Override
    public void cleanImageMongodb(String playerName, String fileName) {
        String gridFsFileName = buildImageFileName(playerName, fileName);
        deleteExistingGridFsFiles(gridFsFileName);
        playerImagesCache.invalidate(gridFsFileName);
    }

    @Override
    public void cleanSavedGameMongodb(String playerName) {
        String key = playerName + "SavedGame";
        savedGamesCollection.deleteMany(Filters.eq("name", key));
        savedGamesCache.invalidate(key);
    }

    @Override
    public SavedGame loadSavedGameIntoMongodb(SavedGame savedGame, String playerName) {
        String key = playerName + "SavedGame";
        Document doc = Document.parse(gson.toJson(savedGame));
        doc.put("name", key);

        savedGamesCollection.replaceOne(
                Filters.eq("name", key),
                doc,
                new ReplaceOptions().upsert(true)
        );

        // Атомарное обновление L1 Caffeine (Check-Then-Act)
        savedGamesCache.put(key, savedGame);
        return savedGame;
    }

    @Override
    public SavedGame loadSavedGameFromMongodb(String playerName) {
        String key = playerName + "SavedGame";

        // 1. Неблокирующее чтение из L1 Caffeine
        SavedGame cached = savedGamesCache.getIfPresent(key);
        if (cached != null) {
            return cached;
        }

        // 2. Сетевой запрос в MongoDB вне блокировок кэша
        Document doc = savedGamesCollection.find(Filters.eq("name", key)).first();
        if (doc == null) {
            return null;
        }

        SavedGame loaded = gson.fromJson(doc.toJson(), SavedGame.class);
        savedGamesCache.put(key, loaded);
        return loaded;
    }

    @Override
    public void loadSnapShotIntoMongodb(String playerName, String fileName, byte[] data) {
        String gridFsFileName = buildImageFileName(playerName, fileName);
        uploadToGridFS(gridFsFileName, data);
        playerImagesCache.put(gridFsFileName, data);
    }

    @Override
    public void loadMugShotIntoMongodb(String playerName, byte[] data) {
        String gridFsFileName = playerName + ".jpg";
        uploadToGridFS(gridFsFileName, data);
        playerImagesCache.put(gridFsFileName, data);
    }

    @Override
    public byte[] loadByteArrayFromMongodb(String playerName, String fileName) {
        String gridFsFileName = buildImageFileName(playerName, fileName);

        // 1. Неблокирующее чтение из L1 Caffeine
        byte[] cached = playerImagesCache.getIfPresent(gridFsFileName);
        if (cached != null) {
            return cached;
        }

        // 2. Потоковая выгрузка из GridFS вне блокировок кэша
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            gridFSBucket.downloadToStream(gridFsFileName, bos);
            byte[] bytes = bos.toByteArray();
            playerImagesCache.put(gridFsFileName, bytes);
            return bytes;
        } catch (Exception e) {
            log.warn("⚠️ Файл {} не найден в GridFS или ошибка чтения: {}", gridFsFileName, e.getMessage());
            return new byte[0];
        }
    }

    @Override
    public void prepareMongoDBForNewPlayer(String playerName) {
        // Параллельная загрузка 3 стартовых изображений на виртуальных потоках Loom
        CompletableFuture<Void> f1 = CompletableFuture.runAsync(
                () -> uploadTemplateForPlayer("Player", playerName + ".jpg"), virtualExecutor);
        CompletableFuture<Void> f2 = CompletableFuture.runAsync(
                () -> uploadTemplateForPlayer("PlayerdeskTopSnapShotBest", playerName + "deskTopSnapShotBest.jpg"), virtualExecutor);
        CompletableFuture<Void> f3 = CompletableFuture.runAsync(
                () -> uploadTemplateForPlayer("PlayerdeskTopSnapShot", playerName + "deskTopSnapShot.jpg"), virtualExecutor);

        CompletableFuture.allOf(f1, f2, f3).join();
    }

    private void uploadTemplateForPlayer(String templateKey, String targetGridFsName) {
        byte[] data = templateImagesRam.get(templateKey);
        if (data == null) {
            log.error("❌ Шаблон {} отсутствует в RAM, пропуск инициализации для {}", templateKey, targetGridFsName);
            return;
        }
        uploadToGridFS(targetGridFsName, data);
        playerImagesCache.put(targetGridFsName, data);
    }

    private void uploadToGridFS(String fullFileName, byte[] data) {
        // Удаляем старые версии файла перед записью, чтобы не копить дубли в fs.chunks
        deleteExistingGridFsFiles(fullFileName);

        GridFSUploadOptions options = new GridFSUploadOptions()
                .chunkSizeBytes(GRIDFS_CHUNK_SIZE)
                .metadata(new Document("type", "jpg"));

        try (var uploadStream = gridFSBucket.openUploadStream(fullFileName, options)) {
            uploadStream.write(data);
            ObjectId fileId = uploadStream.getObjectId();
            log.info("📸 Файл {} сохранен в GridFS. ID: {}", fullFileName, fileId);
        } catch (Exception e) {
            log.error("❌ Ошибка записи файла {} в GridFS: {}", fullFileName, e.getMessage());
            throw new IllegalStateException("Failed to upload file to GridFS: " + fullFileName, e);
        }
    }
    private void deleteExistingGridFsFiles(String fullFileName) {
        gridFSBucket.find(Filters.eq("filename", fullFileName))
                .forEach(file -> gridFSBucket.delete(file.getId()));
    }
    private String buildImageFileName(String playerName, String fileName) {
        return "mugShot".equals(fileName) ? playerName + ".jpg" : playerName + fileName + ".jpg";
    }
}
