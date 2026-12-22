package ru.itmo.routes.service;

/** Точки искусственного отказа бизнес-логики между обращениями к БД и файловому хранилищу. */
public enum ImportFailStage {
    NONE,
    AFTER_STORAGE_PREPARE,
    AFTER_DB_PREPARE,
    AFTER_STORAGE_COMMIT
}
