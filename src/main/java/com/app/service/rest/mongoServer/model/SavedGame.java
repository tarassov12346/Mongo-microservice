package com.app.service.rest.mongoServer.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Модель данных (DTO / BSON-документ) для сохранения состояния незавершённой игровой партии.
 * Сериализуется в JSON/BSON и хранится в коллекции `saved_games` базы данных MongoDB.
 *
 * Архитектурные особенности для учебного проекта:
 * 1. Почему здесь безопасно использовать `@Data` (в отличие от JPA-сущностей в PostgreSQL):
 *    Это обычный POJO-контейнер без прокси Hibernate, ленивых связей (LAZY) и управления
 *    состоянием со стороны Persistence Context, поэтому генерация equals/hashCode/toString безопасна.
 * 2. Почему здесь НЕ ставится аннотация `@Component`:
 *    Модель представляет собой не singleton-бин сервиса, а объект данных, экземпляры которого
 *    создаются под каждого конкретного игрока при сохранении или загрузке партии.
 */
@Data               // Lombok: генерирует геттеры, сеттеры, equals, hashCode и toString
@NoArgsConstructor  // Пустой конструктор: необходим библиотеке Gson для десериализации BSON-документа из MongoDB
@AllArgsConstructor // Полный конструктор: используется в SnapshotGrpcService при сборке объекта из gRPC-запроса
public class SavedGame {

    /** Уникальное имя игрока, которому принадлежит сохранённая партия. */
    private String playerName;

    /** Накопленный счёт игрока на момент постановки партии на паузу / сохранения. */
    private int playerScore;

    /** Двумерная символьная матрица, отражающая текущее состояние стакана Тетриса (фигуры и пустые клетки). */
    private char[][] cells;
}
