package com.app.service.rest.mongoServer.configuration;

import lombok.extern.slf4j.Slf4j;
import net.devh.boot.grpc.server.serverfactory.GrpcServerConfigurer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.Executors;

/**
 * Конфигурационный класс для интеграции gRPC-сервера с виртуальными потоками Java 21 (Project Loom).
 *
 * Архитектурный смысл:
 * В микросервисе одновременно работают два сетевых сервера:
 * 1. Встроенный Tomcat (порт 3333) — обслуживает административные REST-запросы.
 * 2. Netty gRPC-сервер (порт 6565) — обслуживает высокоскоростной бинарный трафик (скриншоты, дампы игр).
 *
 * Свойство `spring.threads.virtual.enabled=true` в конфигурации Spring Boot автоматически переводит
 * на виртуальные потоки только Tomcat, оставляя gRPC-сервер на классическом пуле потоков ОС (CachedThreadPool).
 * Данный бин устраняет этот перекос и переводит обработку всех входящих RPC-вызовов на Project Loom.
 */
@Configuration
@Slf4j // 👈 Добавляем логгер через Lombok
public class ThreadingConfig {
    /**
     * Создаёт конфигуратор gRPC-сервера, который подменяет его стандартный исполнительный пул
     * на фабрику виртуальных потоков (`Executors.newVirtualThreadPerTaskExecutor()`).
     */
    @Bean
    @ConditionalOnProperty(name = "spring.threads.virtual.enabled", havingValue = "true")
    public GrpcServerConfigurer grpcVirtualThreadsConfigurer() {
        log.info("🚀🚀🚀 [MONGO-SERVER v3.0] КОНТЕЙНЕР УСПЕШНО ОБНОВЛЕН! gRPC переведен на виртуальные потоки Loom.");
        return serverBuilder -> serverBuilder.executor(Executors.newVirtualThreadPerTaskExecutor());
    }
}
