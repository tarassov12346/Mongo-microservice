package com.app.service.rest.mongoServer;

import com.app.service.rest.mongoServer.daoservice.DaoMongoService;
import com.app.service.grpc.*;             // Импорт сгенерированных gRPC классов
import com.app.service.rest.mongoServer.model.SavedGame;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnsafeByteOperations;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;       // Импорт для стримов gRPC
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.devh.boot.grpc.server.service.GrpcService;

import java.util.Arrays;
import java.util.List;


/**
 * Высокоскоростной gRPC-сервис (Netty HTTP/2, порт 6565) для горячего бинарного трафика.
 *
 * Архитектурные особенности:
 * 1. Исполнение на Project Loom: благодаря GrpcLoomConfig каждый входящий RPC-вызов
 *    обрабатывается в легковесном виртуальном потоке Java 21 (без блокировки потоков ОС).
 * 2. Бинарный протокол Protobuf: скриншоты, фото профиля и дампы игрового стакана передаются
 *    напрямую в бинарном виде без накладных расходов текстового JSON и Base64-кодирования.
 * 3. Единый контракт ошибок: при любом сбое БД клиенту возвращается стандартизированный
 *    gRPC-статус `Status.INTERNAL` с описанием причины через `StreamObserver.onError()`.
 */
@Slf4j                   // Lombok: генерирует SLF4J-логгер `log`
@GrpcService             // Регистрирует класс как gRPC-сервис в Netty-сервере стартера net.devh
@RequiredArgsConstructor // Lombok: генерирует конструктор для внедрения final-зависимостей
public class SnapshotGrpcService extends SnapshotServiceGrpc.SnapshotServiceImplBase {

    private final DaoMongoService daoMongoService;

    /**
     * Принимает бинарный скриншот игрового окна (текущий или рекордный) и сохраняет его в GridFS.
     *
     *  request     -     запрос с именем игрока, суффиксом файла и массивом байтов изображения
     *  responseObserver - поток ответа клиенту (отправляем подтверждение `success = true` и закрываем вызов)
     */
    @Override
    public void uploadSnapShot(SnapshotRequest request, StreamObserver<SnapshotResponse> responseObserver) {
        try {
            log.info("🛰️ gRPC uploadSnapShot для игрока: {}, файл: {}", request.getPlayerName(), request.getFileName());
            daoMongoService.loadSnapShotIntoMongodb(
                    request.getPlayerName(),
                    request.getFileName(),
                    request.getData().toByteArray()
            );

            responseObserver.onNext(SnapshotResponse.newBuilder()
                    .setSuccess(true)
                    .setMessage("Snapshot saved successfully")
                    .build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            log.error("❌ Ошибка gRPC uploadSnapShot: {}", e.getMessage());
            responseObserver.onError(Status.INTERNAL
                    .withDescription("Failed to upload snapshot")
                    .withCause(e)
                    .asRuntimeException());
        }
    }

    /**
     * Принимает фотографию профиля игрока (MugShot) и сохраняет её в GridFS под именем `{playerName}.jpg`.
     */
    @Override
    public void uploadMugShot(MugShotRequest request, StreamObserver<SnapshotResponse> responseObserver) {
        try {
            log.info("🛰️ gRPC uploadMugShot для игрока: {}", request.getPlayerName());
            daoMongoService.loadMugShotIntoMongodb(
                    request.getPlayerName(),
                    request.getData().toByteArray()
            );

            responseObserver.onNext(SnapshotResponse.newBuilder()
                    .setSuccess(true)
                    .setMessage("MugShot saved successfully")
                    .build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            log.error("❌ Ошибка gRPC uploadMugShot: {}", e.getMessage());
            responseObserver.onError(Status.INTERNAL
                    .withDescription("Failed to upload mugshot")
                    .withCause(e)
                    .asRuntimeException());
        }
    }

    /**
     * Возвращает бинарное содержимое изображения из L1-кэша Caffeine или потоком из GridFS.
     *
     * Оптимизация Zero-Copy (`UnsafeByteOperations.unsafeWrap`):
     * Стандартный `ByteString.copyFrom(data)` выделяет в куче JVM новый массив и копирует в него все байты.
     * `unsafeWrap(data)` оборачивает существующий `byte[]` напрямую без копирования в памяти
     * (безопасно, так как массив байтов далее нигде не модифицируется), снижая нагрузку на CPU и ZGC.
     */
    @Override
    public void downloadBytes(DownloadRequest request, StreamObserver<DownloadResponse> responseObserver) {
        try {
            byte[] data = daoMongoService.loadByteArrayFromMongodb(request.getPlayerName(), request.getFileName());
            ByteString payload = (data != null && data.length > 0)
                    ? UnsafeByteOperations.unsafeWrap(data)
                    : ByteString.EMPTY;

            responseObserver.onNext(DownloadResponse.newBuilder()
                    .setData(payload)
                    .build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            log.error("❌ Ошибка gRPC downloadBytes: {}", e.getMessage());
            responseObserver.onError(Status.INTERNAL
                    .withDescription("Failed to download bytes")
                    .withCause(e)
                    .asRuntimeException());
        }
    }

    /**
     * Сохраняет состояние незавершённой игровой партии в MongoDB.
     *
     * Зачем выполняется преобразование `List<String>` -> `char[][]`:
     * В синтаксисе Protobuf (.proto) отсутствует прямая поддержка двумерных массивов (нельзя объявить `char[][]`),
     * поэтому при передаче по сети каждая строка игрового стакана Тетриса упаковывается в `String`
     * внутри одномерного списка `repeated string rows`. Здесь мы распаковываем строки обратно
     * в двумерную символьную матрицу `char[][]` для сохранения в модель `SavedGame`.
     */
    @Override
    public void saveGame(SaveGameRequest request, StreamObserver<SnapshotResponse> responseObserver) {
        try {
            List<String> rowsList = request.getRowsList();
            char[][] cells = new char[rowsList.size()][];
            for (int i = 0; i < rowsList.size(); i++) {
                cells[i] = rowsList.get(i).toCharArray();
            }

            SavedGame savedGame = new SavedGame(
                    request.getPlayerName(),
                    request.getPlayerScore(),
                    cells
            );

            daoMongoService.loadSavedGameIntoMongodb(savedGame, savedGame.getPlayerName());

            responseObserver.onNext(SnapshotResponse.newBuilder()
                    .setSuccess(true)
                    .setMessage("Game saved successfully")
                    .build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            log.error("❌ Ошибка gRPC saveGame: {}", e.getMessage());
            responseObserver.onError(Status.INTERNAL
                    .withDescription("Failed to save game")
                    .withCause(e)
                    .asRuntimeException());
        }
    }

    /**
     * Загружает сохранённую партию игрока при возобновлении игры.
     * Выполняет обратную упаковку двумерной матрицы `char[][]` из `SavedGame` в список строк
     * Protobuf (`repeated string rows`); если сохранение отсутствует, возвращает флаг `found = false`.
     */
    @Override
    public void getSavedGame(GetSavedGameRequest request, StreamObserver<GetSavedGameResponse> responseObserver) {
        try {
            SavedGame game = daoMongoService.loadSavedGameFromMongodb(request.getPlayerName());
            GetSavedGameResponse.Builder responseBuilder = GetSavedGameResponse.newBuilder();

            if (game != null && game.getCells() != null) {
                List<String> rows = Arrays.stream(game.getCells())
                        .map(String::new)
                        .toList();

                responseBuilder.setFound(true)
                        .setPlayerName(game.getPlayerName())
                        .setPlayerScore(game.getPlayerScore())
                        .addAllRows(rows);
            } else {
                responseBuilder.setFound(false);
            }

            responseObserver.onNext(responseBuilder.build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            log.error("❌ Ошибка gRPC getSavedGame: {}", e.getMessage());
            responseObserver.onError(Status.INTERNAL
                    .withDescription("Failed to fetch saved game")
                    .withCause(e)
                    .asRuntimeException());
        }
    }
}