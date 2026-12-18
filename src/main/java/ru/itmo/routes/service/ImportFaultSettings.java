package ru.itmo.routes.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class ImportFaultSettings {
    private final AtomicReference<ImportFailStage> stage;

    public ImportFaultSettings(@Value("${app.import.fail-stage:NONE}") ImportFailStage initialStage) {
        this.stage = new AtomicReference<>(initialStage == null ? ImportFailStage.NONE : initialStage);
    }

    public ImportFailStage getStage() {
        return stage.get();
    }

    public void setStage(ImportFailStage nextStage) {
        stage.set(Objects.requireNonNull(nextStage));
    }

    public void check(ImportFailStage currentStage) {
        if (stage.get() == currentStage) {
            throw new IllegalStateException("Искусственный сбой бизнес-логики на этапе " + currentStage);
        }
    }
}
