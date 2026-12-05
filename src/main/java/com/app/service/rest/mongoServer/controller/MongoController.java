package com.app.service.rest.mongoServer.controller;

import com.app.service.rest.mongoServer.daoservice.DaoMongoService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Административный REST-контроллер микросервиса MongoDB (HTTP порт 3333).
 *
 * Обслуживает редкие управляющие команды от игрового движка (через Feign Client):
 * инициализацию стартовых заглушек для нового игрока и удаление данных из БД.
 *
 * Почему методы вызываются синхронно (без CompletableFuture.runAsync):
 * Tomcat при `spring.threads.virtual.enabled=true` уже обрабатывает каждый HTTP-запрос
 * в отдельном виртуальном потоке (Project Loom) и не блокирует потоки ОС при ожидании ответа от БД.
 * Синхронный вызов исключает «слепой» запуск в фоне (fire-and-forget): клиент получает HTTP 200 OK
 * только после реального завершения записи/удаления в MongoDB, а при сбое СУБД — честную ошибку 500.
 */


@RestController
@RequiredArgsConstructor
@Slf4j
public class MongoController {

    private final DaoMongoService daoMongoService;

    @DeleteMapping("/delete")
    public void doDeleteGame(@RequestParam String playerName) {
        log.info("🗑️ HTTP DELETE /delete: очистка сохранений игрока {}", playerName);
        daoMongoService.cleanSavedGameMongodb(playerName);
    }

    /**
     * Подготавливает профиль нового игрока в файловом хранилище MongoDB GridFS.
     *
     * Логика идемпотентной инициализации:
     * 1. Сначала проверяет наличие стартового изображения игрока (`{playerName}.jpg`) в коллекции `fs.files`.
     * 2. Если файл уже существует (повторный вход игрока), операция мгновенно завершается без лишней записи.
     * 3. Если игрок зашёл впервые, запускается параллельная загрузка 3 шаблонных картинок-заглушек
     *    (аватар, текущий скриншот рабочего стола и скриншот лучшего результата).
     */

    @PostMapping("/prepare")
    public void prepare(@RequestParam String playerName) {
        log.info("⚙️ HTTP POST /prepare: проверка/инициализация профиля игрока {}", playerName);
        if (!daoMongoService.isImageFilePresentInMongoDB(playerName)) {
            daoMongoService.prepareMongoDBForNewPlayer(playerName);
        }
    }

    @DeleteMapping("/delete_image")
    public void doDeleteImage(@RequestParam String playerName, @RequestParam String fileName) {
        log.info("🗑️ HTTP DELETE /delete_image: удаление файла {} для игрока {}", fileName, playerName);
        daoMongoService.cleanImageMongodb(playerName, fileName);
    }
}
