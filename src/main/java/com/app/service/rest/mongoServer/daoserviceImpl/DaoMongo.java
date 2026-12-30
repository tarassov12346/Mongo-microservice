package com.app.service.rest.mongoServer.daoserviceImpl;

import com.app.service.rest.mongoServer.daoservice.DaoMongoService;
import com.app.service.rest.mongoServer.model.SavedGame;
import com.github.benmanes.caffeine.cache.Cache;
import com.google.gson.Gson;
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
import org.springframework.cache.CacheManager;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Реализация слоя доступа к MongoDB, файловому хранилищу GridFS и неблокирующему L1-кэшу Caffeine.
 *
 * Ключевые архитектурные решения:
 * 1. Динамическая БД (`MongoDatabaseFactory`): имя базы автоматически берётся из `spring.data.mongodb.uri`
 *    (`shopDB` локально и `game` в Docker/Codespaces) без хардкода в Java-коде.
 * 2. B-Tree индекс на `saved_games.name`: исключает полное сканирование коллекции (COLLSCAN) при поиске и Upsert.
 * 3. Lock-Free Caffeine: вместо прокси-аннотаций `@Cacheable` / `@CacheEvict` (которые могут вызывать
 *    Thread Pinning на мониторах `ConcurrentHashMap.compute()` в Java 21) используются нативные кэши
 *    (`saved_games` и `player_images`) по паттерну Check-Then-Act.
 * 4. Параллелизация в Project Loom: стартовая инициализация 3 картинок нового игрока выполняется
 *    одновременно через `CompletableFuture.runAsync(..., applicationTaskExecutor)` без утечки в `ForkJoinPool.commonPool()`.
 */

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
    // Внедряем управляемый Spring Boot исполнитель задач (Lombok добавит его в конструктор).
    // При включенном spring.threads.virtual.enabled=true под капотом работают Virtual Threads,
    // что исключает побег параллельных загрузок GridFS в системный ForkJoinPool.commonPool().
    private final Executor applicationTaskExecutor;
    private MongoDatabase database;
    private GridFSBucket gridFSBucket;
    private MongoCollection<Document> savedGamesCollection;
    // Изолированные нативные кэш-контуры Caffeine в обход прокси Spring Cache
    private Cache<String, SavedGame> savedGamesCache;
    private Cache<String, byte[]> playerImagesCache;
    // Буфер стартовых картинок-заглушек в RAM (читаются из classpath один раз при запуске)
    private final Map<String, byte[]> templateImagesRam = new ConcurrentHashMap<>();

    // ==================================================================================
    // ПОЧЕМУ @PostConstruct + .getNativeCache():
    // 1. В конструкторе целевые контуры ("saved_games", "player_images") внутри
    //    CacheManager еще не проинициализированы настройками из mongo-server.properties,
    //    а драйвер MongoDB и GridFSBucket требуют однократного связывания после инъекции зависимостей.
    // 2. Аннотация @PostConstruct гарантирует готовность CacheManager и безопасное
    //    извлечение нативных объектов Caffeine (без прокси Spring Cache и регистрации
    //    их как отдельных бинов), а также создание B-Tree индекса и прогрев шаблонов в RAM.
    // ==================================================================================

    @PostConstruct
    @SuppressWarnings("unchecked")
    public void init() {
        this.database = mongoDatabaseFactory.getMongoDatabase();
        this.gridFSBucket = GridFSBuckets.create(database);
        this.savedGamesCollection = database.getCollection(COLLECTION_SAVED_GAMES);

        // Создаем уникальный B-Tree индекс для исключения Collection Scan при поиске и апсерте сохранений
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

    // ==================================================================================
    // ПОЧЕМУ ClassPathResource + ПРОГРЕВ В RAM (templateImagesRam):
    // 1. Внутри Docker-контейнера приложение упаковано в единый JAR-архив, поэтому чтение
    //    через относительные пути диска (System.getProperty("user.dir")) ломается.
    //    ClassPathResource читает ресурсы напрямую изнутри app.jar на любой ОС (Windows/Linux).
    // 2. Шаблонные заглушки одинаковы для всех новых игроков: однократная выгрузка их байтов
    //    в ConcurrentHashMap при старте исключает повторный дисковый I/O при вызове /prepare.
    // ==================================================================================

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

    /**
     * Сохраняет партию игрока в коллекцию `saved_games` атомарной операцией `replaceOne` (upsert)
     * по уникальному индексу `name` и обновляет запись в L1-кэше Caffeine.
     */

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
        savedGamesCache.put(key, savedGame);
        return savedGame;
    }

    /**
     * Загружает сохранённую партию игрока по паттерну неблокирующего Check-Then-Act:
     * сначала проверяет RAM (Caffeine), при промахе делает сетевой запрос к MongoDB вне блокировок кэша.
     */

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
        // 3. Атомарная CAS-запись загруженного сохранения в L1 Caffeine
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

    /**
     * Возвращает байты изображения: мгновенно из L1-кэша Caffeine либо потоково из GridFS (`downloadToStream`).
     */

    @Override
    public byte[] loadByteArrayFromMongodb(String playerName, String fileName) {
        String gridFsFileName = buildImageFileName(playerName, fileName);

        // 1. Неблокирующее чтение из L1 Caffeine
        byte[] cached = playerImagesCache.getIfPresent(gridFsFileName);
        if (cached != null) {
            return cached;
        }

        // 2. Потоковая выгрузка чанков из GridFS без удержания блокировок кэша (исключает Thread Pinning в Java 21)
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            gridFSBucket.downloadToStream(gridFsFileName, bos);
            byte[] bytes = bos.toByteArray();
        // 3. Атомарная CAS-запись байтов изображения в L1 Caffeine
            playerImagesCache.put(gridFsFileName, bytes);
            return bytes;
        } catch (Exception e) {
            log.warn("⚠️ Файл {} не найден в GridFS или ошибка чтения: {}", gridFsFileName, e.getMessage());
            return new byte[0];
        }
    }

    /**
     * Инициализирует нового игрока: параллельно загружает 3 стартовые картинки-заглушки
     * в GridFS на виртуальных потоках Loom и ожидает завершения всех задач через `allOf().join()`.
     */

    @Override
    public void prepareMongoDBForNewPlayer(String playerName) {
        // Запускаем 3 независимые загрузки в GridFS параллельно на виртуальных потоках Project Loom.
        // Вызов CompletableFuture.runAsync(runnable) без второго аргумента по умолчанию сбрасывает
        // задачи в системный пул тяжелых потоков ОС (ForkJoinPool.commonPool()).
        // Явная передача управляемого Spring-ом applicationTaskExecutor удерживает сетевой I/O
        // строго внутри Project Loom и избавляет от ручного управления пулом.
        CompletableFuture<Void> f1 = CompletableFuture.runAsync(
                () -> uploadTemplateForPlayer("Player", playerName + ".jpg"), applicationTaskExecutor);
        CompletableFuture<Void> f2 = CompletableFuture.runAsync(
                () -> uploadTemplateForPlayer("PlayerdeskTopSnapShotBest", playerName + "deskTopSnapShotBest.jpg"), applicationTaskExecutor);
        CompletableFuture<Void> f3 = CompletableFuture.runAsync(
                () -> uploadTemplateForPlayer("PlayerdeskTopSnapShot", playerName + "deskTopSnapShot.jpg"), applicationTaskExecutor);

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

    /**
     * Записывает бинарный массив в GridFS (разбивая на чанки по 1 МБ в коллекции `fs.chunks`).
     * Предварительно удаляет старые версии файла с тем же именем, чтобы не копить дубликаты в БД,
     * а при ошибке I/O генерирует непроверяемое исключение ({IllegalStateException}) для
     * передачи ошибки в вызывающий gRPC/REST-слой во избежание ложного статуса успеха.
     */


    private void uploadToGridFS(String fullFileName, byte[] data) {
        // GridFS не перезаписывает одноимённые файлы автоматически, а создаёт новые версии.
        // Удаляем предыдущие копии из fs.files и fs.chunks перед загрузкой актуального снимка.
        deleteExistingGridFsFiles(fullFileName);

        GridFSUploadOptions options = new GridFSUploadOptions()
                .chunkSizeBytes(GRIDFS_CHUNK_SIZE)
                .metadata(new Document("type", "jpg"));
        // try-with-resources гарантирует закрытие потока и финальную фиксацию метаданных файла в fs.files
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
