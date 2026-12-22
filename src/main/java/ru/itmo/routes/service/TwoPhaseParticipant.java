package ru.itmo.routes.service;

/** Участник распределённой транзакции двухфазного коммита на уровне бизнес-логики. */
public interface TwoPhaseParticipant {
    String name();

    void prepare();

    void commit();

    void rollback();
}
