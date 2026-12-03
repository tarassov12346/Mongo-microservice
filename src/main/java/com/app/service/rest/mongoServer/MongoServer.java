package com.app.service.rest.mongoServer;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;

/**
 * Главная точка входа микросервиса Mongo-microservice (mongo-service).
 *
 * Назначение сервиса:
 * 1. Хранение бинарных изображений (скриншотов рабочего стола, рекордов и аватарок игроков) в MongoDB GridFS.
 * 2. Сохранение и восстановление состояния незавершённых игровых партий (SavedGame).
 * 3. Взаимодействие с игровым движком по высокоскоростному бинарному протоколу gRPC (порт 6565)
 *    и обслуживание административных REST-запросов (порт 3333).
 */
@SpringBootApplication
// Включает автоматическую регистрацию микросервиса в реестре Netflix Eureka
// и публикацию метаданных (включая gRPC-порт) для динамического обнаружения другими сервисами.
@EnableDiscoveryClient
// Активирует инфраструктуру кэширования Spring Boot, чтобы фреймворк автоматически создал
// бин CacheManager на основе настроек Caffeine из mongo-server.properties.
// ВАЖНО: Декларативные аннотации (@Cacheable / @CacheEvict) в коде НЕ используются —
// из CacheManager в @PostConstruct извлекаются нативные Lock-Free объекты Caffeine
// во избежание Thread Pinning на виртуальных потоках Java 21.
@EnableCaching // <-- Добавляем этот "рубильник"
public class MongoServer {
    public static void main(String[] args) {
        // Указываем базовое имя файла конфигурации (mongo-server.properties вместо стандартного application.properties).
        // В Docker-окружении это значение переопределяется флагом командной строки:
        // --spring.config.name=mongo-server-docker
        System.setProperty("spring.config.name", "mongo-server");
        SpringApplication.run(MongoServer.class, args);
    }
}
