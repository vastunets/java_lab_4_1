package org.sky.service.billing;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.sky.service.exception.DuplicateSubscriptionException;
import org.sky.service.exception.InsufficientFundsException;
import org.sky.service.exception.InvalidEmailException;
import org.sky.service.exception.InvalidPromoCodeException;
import org.sky.service.exception.InvalidSubscriptionException;
import org.sky.service.exception.PromoCodeExpiredException;
import org.sky.service.exception.SubscriptionNotFoundException;
import org.sky.service.model.CloudSync;
import org.sky.service.model.PromoCode;
import org.sky.service.model.SoftwareLicense;
import org.sky.service.model.UserSubscription;
import org.sky.service.repository.SubscriptionRepository;
import org.sky.service.service.impl.EmailNotification;
import org.sky.service.service.impl.SmsNotification;

@Slf4j
public class Main {
    private static final String JDBC_URL = "jdbc:h2:./data/skyservice_db";

    public static void main(String[] args) {
        SubscriptionRepository repository = new SubscriptionRepository(JDBC_URL);
        repository.initDatabase();

        LicenseServer server = new LicenseServer(
                repository,
                new EmailNotification(),
                new SmsNotification()
        );

        if (server.getDatabaseSize() == 0) {
            log.info("=== Первый запуск: БД пуста. Генерируем 30 пользователей через Datafaker ===");
            server.generateUsers(30);
        } else {
            log.info("=== Повторный запуск: загружены сохранённые данные из БД ({} записей) ===",
                    server.getDatabaseSize());
        }

        log.info("=== Аналитика Stream API (из БД H2) ===");
        log.info("Всего подписок в БД: {}", server.getDatabaseSize());
        log.info("Общая расчётная выручка: {}", String.format("%.2f", server.calculateTotalRevenue()));

        double vipThreshold = 5000.0;
        List<SoftwareLicense> vipClients = server.findVipClients(vipThreshold);
        log.info("VIP-клиентов с чеком > {}: {}", vipThreshold, vipClients.size());
        vipClients.stream()
                .limit(5)
                .forEach(sub -> log.info("  VIP: '{}' (email: {}, phone: {}, тариф: {}, итого: {})",
                        sub.getProductName(),
                        sub.getEmail(),
                        sub.getPhone(),
                        sub.getTier(),
                        String.format("%.2f", sub.calculateBillingPrice())));

        log.info("Подписок на тарифе Enterprise: {}", server.countByTier("Enterprise"));
        Map<String, List<SoftwareLicense>> groupedByTier = server.groupByTier();
        groupedByTier.forEach((tier, list) ->
                log.info("  Тариф '{}': {} подписок", tier, list.size()));

        log.info("=== Отправка Email и SMS первым 10 пользователям из БД ===");
        server.notifyFirstUsers(10);

        log.info("=== Проверка сценариев обработки исключений ===");
        int sizeBeforeInvalidAttempts = server.getDatabaseSize();

        try {
            server.processPaymentByEmail("fake@mail.com");
        } catch (SubscriptionNotFoundException e) {
            log.info("[CHECKED: SubscriptionNotFoundException] {}", e.getMessage());
        } catch (InsufficientFundsException | PromoCodeExpiredException e) {
            log.error("[ОШИБКА ОПЛАТЫ] {}", e.getMessage());
        }

        try {
            new UserSubscription("BrokenApp", -100.0, "Individual");
        } catch (InvalidSubscriptionException e) {
            log.info("[UNCHECKED: InvalidSubscriptionException] {}", e.getMessage());
        }

        try {
            PromoCode expiredPromo = PromoCode.builder()
                    .code("OLD2020")
                    .discountPercent(20)
                    .expirationDate(LocalDate.now().minusDays(1))
                    .build();
            UserSubscription sub = new UserSubscription("Editor Pro", 400.0, "Business");
            sub.addOption(new CloudSync("Auto Backup", 150.0));
            sub.applyPromo(expiredPromo);
        } catch (PromoCodeExpiredException e) {
            log.info("[CHECKED: PromoCodeExpiredException] {}", e.getMessage());
        }

        try {
            PromoCode.builder()
                    .code("bad promo")
                    .discountPercent(150)
                    .expirationDate(LocalDate.now().plusDays(10))
                    .build();
        } catch (InvalidPromoCodeException e) {
            log.info("[UNCHECKED: InvalidPromoCodeException] {}", e.getMessage());
        }

        try {
            server.registerSubscription("wrong-email", "+79991112233", new UserSubscription("App", 300.0), 500.0);
        } catch (InvalidEmailException e) {
            log.info("[UNCHECKED: InvalidEmailException] {}", e.getMessage());
        } catch (DuplicateSubscriptionException e) {
            log.error("[ДУБЛИКАТ] {}", e.getMessage());
        }

        try {
            server.registerSubscription("valid@example.com", "bad-phone", new UserSubscription("App", 300.0), 500.0);
        } catch (IllegalArgumentException e) {
            log.info("[UNCHECKED: InvalidPhone] {}", e.getMessage());
        } catch (DuplicateSubscriptionException e) {
            log.error("[ДУБЛИКАТ] {}", e.getMessage());
        }

        repository.findAll().stream().findFirst().ifPresent(existing -> {
            try {
                server.registerSubscription(existing.getEmail(), "+79990001122", new UserSubscription("Dup", 100.0), 500.0);
            } catch (DuplicateSubscriptionException e) {
                log.info("[CHECKED: DuplicateSubscriptionException] {}", e.getMessage());
            }
        });

        log.info("Записей в БД до/после попыток некорректной регистрации: {} -> {}",
                sizeBeforeInvalidAttempts, server.getDatabaseSize());
        log.info("=== Программа успешно завершила работу ===");
    }
}
