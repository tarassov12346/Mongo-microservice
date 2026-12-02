package com.app.service.rest.mongoServer.daoservice;

import com.app.service.rest.mongoServer.model.SavedGame;

public interface DaoMongoService {

    void prepareMongoDBForNewPlayer(String playerName);

    boolean isImageFilePresentInMongoDB(String fileName);

    boolean isSavedGamePresentInMongoDB(String fileName);

    void cleanImageMongodb(String playerName, String fileName);

    void cleanSavedGameMongodb(String playerName);

    SavedGame loadSavedGameIntoMongodb(SavedGame savedGame, String playerName);

    SavedGame loadSavedGameFromMongodb(String playerName);

    void loadSnapShotIntoMongodb(String playerName, String fileName, byte[] data);

    void loadMugShotIntoMongodb(String playerName, byte[] data);

    byte[] loadByteArrayFromMongodb(String playerName, String fileName);
}
