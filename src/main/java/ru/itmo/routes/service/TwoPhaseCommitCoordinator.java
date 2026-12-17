package ru.itmo.routes.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import java.util.List;

/**
 * Координатор двухфазного коммита (2PC) на уровне бизнес-логики приложения.
 * <p>
 * На первой фазе последовательно вызывает {@link TwoPhaseParticipant#prepare()} у всех участников.
 * Если все участники подтвердили готовность и проверочное действие между фазами завершилось без ошибок,
 * переходит ко второй фазе и вызывает {@link TwoPhaseParticipant#commit()}. При любом исключении
 * выполняет откат/компенсацию в обратном порядке.
 */
@Component
public class TwoPhaseCommitCoordinator {
    private static final Logger LOG = LoggerFactory.getLogger(TwoPhaseCommitCoordinator.class);

    public void execute(List<TwoPhaseParticipant> participants, Runnable afterAllPrepared) {
        int touchedOnPrepare = 0;
        try {
            for (TwoPhaseParticipant participant : participants) {
                touchedOnPrepare++;
                participant.prepare();
            }
            if (afterAllPrepared != null) {
                afterAllPrepared.run();
            }
        } catch (Throwable failure) {
            rollback(participants, touchedOnPrepare - 1);
            throw failure;
        }

        try {
            for (TwoPhaseParticipant participant : participants) {
                participant.commit();
            }
        } catch (Throwable failure) {
            rollback(participants, participants.size() - 1);
            throw failure;
        }
    }

    private void rollback(List<TwoPhaseParticipant> participants, int fromIndex) {
        for (int index = Math.min(fromIndex, participants.size() - 1); index >= 0; index--) {
            TwoPhaseParticipant participant = participants.get(index);
            try {
                participant.rollback();
            } catch (RuntimeException rollbackError) {
                LOG.error("Ошибка отката участника двухфазного коммита {}", participant.name(), rollbackError);
            }
        }
    }
}
