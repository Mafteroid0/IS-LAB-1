package ru.itmo.routes.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import ru.itmo.routes.model.Account;
import ru.itmo.routes.repository.AccountRepository;
import ru.itmo.routes.service.WriteCoordinator;
import java.util.List;

/**
 * При наличии APP_ADMIN_PASSWORD создаёт отсутствующие в БД учётные записи администраторов из APP_ADMINS
 * до открытия HTTP-порта встроенного сервера, чтобы они были доступны с первого запроса после старта.
 */
@Component
public class AdminBootstrapInitializer implements SmartInitializingSingleton {
    private static final Logger LOG = LoggerFactory.getLogger(AdminBootstrapInitializer.class);

    private final List<String> admins;
    private final String adminPassword;
    private final AccountRepository accounts;
    private final PasswordEncoder encoder;
    private final WriteCoordinator changes;
    private final TransactionTemplate transaction;

    public AdminBootstrapInitializer(@Value("${app.admins:}") List<String> admins,
                                     @Value("${app.admin-password:${APP_ADMIN_PASSWORD:}}") String adminPassword,
                                     AccountRepository accounts,
                                     PasswordEncoder encoder,
                                     WriteCoordinator changes,
                                     TransactionTemplate transaction) {
        this.admins = admins.stream().map(String::strip).filter(s -> !s.isEmpty()).toList();
        this.adminPassword = adminPassword == null ? "" : adminPassword;
        this.accounts = accounts;
        this.encoder = encoder;
        this.changes = changes;
        this.transaction = transaction;
    }

    @Override
    public void afterSingletonsInstantiated() {
        ensureAdminAccounts();
    }

    public void ensureAdminAccounts() {
        if (admins.isEmpty() || adminPassword.length() < 8) {
            return;
        }
        transaction.executeWithoutResult(status -> {
            changes.changed();
            for (String username : admins) {
                if (accounts.findByUsername(username).isEmpty()) {
                    accounts.saveAndFlush(new Account(username, encoder.encode(adminPassword)));
                    LOG.info("Создана стартовая учётная запись администратора: {}", username);
                }
            }
        });
    }
}
