package com.app.service.rest.mongoServer.configuration;

import lombok.extern.slf4j.Slf4j;
import net.devh.boot.grpc.server.serverfactory.GrpcServerConfigurer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

@Configuration
@Slf4j // 👈 Добавляем логгер через Lombok
public class ThreadingConfig {
    @Bean
    @ConditionalOnProperty(name = "spring.threads.virtual.enabled", havingValue = "true")
    public GrpcServerConfigurer grpcVirtualThreadsConfigurer() {
        log.info("🚀🚀🚀 [MONGO-SERVER v3.0] КОНТЕЙНЕР УСПЕШНО ОБНОВЛЕН! gRPC переведен на виртуальные потоки Loom.");
        return serverBuilder -> serverBuilder.executor(Executors.newVirtualThreadPerTaskExecutor());
    }
}
