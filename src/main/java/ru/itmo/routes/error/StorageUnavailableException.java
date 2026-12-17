package ru.itmo.routes.error;

public class StorageUnavailableException extends RuntimeException {
    public StorageUnavailableException(Throwable cause) {
        super("Файловое хранилище временно недоступно", cause);
    }

    public StorageUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
