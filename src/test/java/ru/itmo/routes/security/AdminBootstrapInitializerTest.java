package ru.itmo.routes.security;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.itmo.routes.model.Account;
import ru.itmo.routes.repository.AccountRepository;
import ru.itmo.routes.service.WriteCoordinator;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AdminBootstrapInitializerTest {
    @Test
    void seedsMissingAdminAccountsOnlyWhenPasswordIsConfigured() {
        AccountRepository accounts = mock(AccountRepository.class);
        WriteCoordinator changes = mock(WriteCoordinator.class);
        TransactionTemplate tx = new TransactionTemplate(mock(PlatformTransactionManager.class));
        AppPasswordEncoder encoder = new AppPasswordEncoder();

        // Без пароля инициализатор ничего не создаёт
        new AdminBootstrapInitializer(List.of("boss"), "", accounts, encoder, changes, tx).ensureAdminAccounts();
        verifyNoInteractions(accounts, changes);

        // При заданном APP_ADMIN_PASSWORD создаётся только отсутствующий администратор
        when(accounts.findByUsername("boss")).thenReturn(Optional.empty());
        when(accounts.findByUsername("existing")).thenReturn(Optional.of(new Account("existing", "hash")));

        new AdminBootstrapInitializer(List.of("boss", "existing"), "password123", accounts, encoder, changes, tx)
                .ensureAdminAccounts();

        verify(changes).changed();
        ArgumentCaptor<Account> saved = ArgumentCaptor.forClass(Account.class);
        verify(accounts, times(1)).saveAndFlush(saved.capture());
        assertEquals("boss", saved.getValue().getUsername());
        assertTrue(encoder.matches("password123", saved.getValue().getPasswordHash()));
    }
}
