package com.app.service.rest.mongoServer.controller;

import com.app.service.rest.mongoServer.daoservice.DaoMongoService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;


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
