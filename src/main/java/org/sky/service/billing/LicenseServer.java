package org.sky.service.billing;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.datafaker.Faker;
import org.sky.service.exception.DuplicateSubscriptionException;
import org.sky.service.exception.InsufficientFundsException;
import org.sky.service.exception.InvalidEmailException;
import org.sky.service.exception.PromoCodeExpiredException;
import org.sky.service.exception.SubscriptionNotFoundException;
import org.sky.service.model.CloudSync;
import org.sky.service.model.CorporateSubscription;
import org.sky.service.model.PromoCode;
import org.sky.service.model.SoftwareLicense;
import org.sky.service.model.UserSubscription;
import org.sky.service.repository.SubscriptionRepository;
import org.sky.service.service.NotificationService;

@Slf4j
@RequiredArgsConstructor
public class LicenseServer {
    private static final String EMAIL_REGEX = "^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$";
    private static final String PHONE_REGEX = "^(\\+7|8)\\d{10}$";

    @NonNull
    private final SubscriptionRepository repository;

    @NonNull
    private final NotificationService emailNotificationService;

    @NonNull
    private final NotificationService smsNotificationService;

    public void registerSubscription(String email, String phone, SoftwareLicense sub, double initialBalance)
            throws DuplicateSubscriptionException {
        if (email == null || !email.matches(EMAIL_REGEX)) {
            throw new InvalidEmailException("Некорректный email при регистрации: " + email);
        }
        if (phone == null || !phone.matches(PHONE_REGEX)) {
            throw new IllegalArgumentException("Некорректный номер телефона при регистрации: " + phone);
        }
        if (sub == null) {
            throw new IllegalArgumentException("Подписка не может быть null.");
        }
        if (initialBalance < 0) {
            throw new IllegalArgumentException("Начальный баланс не может быть отрицательным: " + initialBalance);
        }
        if (repository.existsByEmail(email)) {
            throw new DuplicateSubscriptionException("Подписка с email '" + email + "' уже зарегистрирована в БД.");
        }

        sub.setEmail(email);
        sub.setPhone(phone);
        repository.save(email, phone, sub, initialBalance);
    }

    public void processPaymentByEmail(String email)
            throws SubscriptionNotFoundException, InsufficientFundsException, PromoCodeExpiredException {
        SoftwareLicense sub = repository.findByEmail(email)
                .orElseThrow(() -> new SubscriptionNotFoundException(
                        "Пользователь с email " + email + " не зарегистрирован в базе данных!"
                ));

        try {
            if (sub.getAppliedPromo() != null && sub.getAppliedPromo().isExpired()) {
                throw new PromoCodeExpiredException(
                        "Срок действия промокода '" + sub.getAppliedPromo().getCode() + "' истёк!"
                );
            }

            double finalPrice = sub.calculateBillingPrice();
            double currentBalance = repository.findBalanceByEmail(email).orElse(0.0);

            if (currentBalance < finalPrice) {
                throw new InsufficientFundsException(
                        String.format("Недостаточно средств для %s: баланс %.2f, требуется %.2f",
                                email, currentBalance, finalPrice)
                );
            }

            double newBalance = Math.round((currentBalance - finalPrice) * 100.0) / 100.0;
            repository.updateBalance(email, newBalance);

            String message = String.format(
                    "Оплачена подписка '%s' (тариф: %s). Списано: %.2f. Остаток: %.2f",
                    sub.getProductName(),
                    sub.getTier(),
                    finalPrice,
                    newBalance
            );
            emailNotificationService.sendNotification(message, email);
            if (sub.getPhone() != null && !sub.getPhone().isBlank()) {
                smsNotificationService.sendNotification(message, sub.getPhone());
            }
        } finally {
            log.info("Завершена попытка проведения платежа для: {}", email);
        }
    }

    public void notifyFirstUsers(int limit) {
        repository.findAll().stream()
                .limit(limit)
                .forEach(sub -> {
                    String msg = String.format(
                            "Напоминание о подписке '%s' (тариф: %s, чек: %.2f)",
                            sub.getProductName(),
                            sub.getTier(),
                            sub.calculateBillingPrice()
                    );
                    emailNotificationService.sendNotification(msg, sub.getEmail());
                    smsNotificationService.sendNotification(msg, sub.getPhone());
                });
    }

    public void generateUsers(int count) {
        Faker faker = new Faker();
        Random random = new Random();
        String[] tiers = {"Individual", "Business", "Enterprise"};
        String[] optionNames = {"Git Cloud Sync", "Auto Backup", "Team Workspace", "4K Streaming", "Priority Support"};

        int created = 0;
        while (created < count) {
            String email = faker.internet().emailAddress();
            if (!email.matches(EMAIL_REGEX) || repository.existsByEmail(email)) {
                continue;
            }

            String phone = "+79" + String.format("%09d", random.nextInt(1_000_000_000));
            String ownerAndProduct = faker.name().fullName() + " — " + faker.app().name();
            double basePrice = 200 + random.nextInt(1800);
            String tier = tiers[random.nextInt(tiers.length)];
            double balance = 2000 + random.nextInt(30000);

            SoftwareLicense sub;
            if (random.nextBoolean()) {
                sub = UserSubscription.builder()
                        .productName(ownerAndProduct)
                        .basePrice(basePrice)
                        .tier(tier)
                        .build();
            } else {
                sub = CorporateSubscription.builder()
                        .productName(ownerAndProduct)
                        .basePrice(basePrice)
                        .tier(tier)
                        .activeLicensesCount(2 + random.nextInt(5))
                        .build();
            }

            int optionsCount = 1 + random.nextInt(3);
            for (int j = 0; j < optionsCount; j++) {
                sub.addOption(CloudSync.builder()
                        .title(optionNames[random.nextInt(optionNames.length)])
                        .basePrice(50 + random.nextInt(350))
                        .build());
            }

            if (sub instanceof UserSubscription && random.nextBoolean()) {
                PromoCode promo = PromoCode.builder()
                        .code("PROMO" + (100 + random.nextInt(900)))
                        .discountPercent(5 + random.nextInt(26))
                        .expirationDate(LocalDate.now().plusDays(10 + random.nextInt(90)))
                        .build();
                try {
                    sub.applyPromo(promo);
                } catch (PromoCodeExpiredException e) {
                    log.warn("Пропущен просроченный промокод: {}", e.getMessage());
                }
            }

            try {
                registerSubscription(email, phone, sub, balance);
                created++;
            } catch (DuplicateSubscriptionException ignored) {
                // Дубликаты уже отфильтрованы проверкой existsByEmail выше
            }
        }
    }

    // Stream API: фильтрация и поиск VIP-клиентов дороже minPrice (данные из БД)
    public List<SoftwareLicense> findVipClients(double minPrice) {
        return repository.findAll().stream()
                .filter(sub -> sub.calculateBillingPrice() > minPrice)
                .toList();
    }

    // Stream API: агрегация общей расчётной выручки по всей БД
    public double calculateTotalRevenue() {
        double sum = repository.findAll().stream()
                .mapToDouble(SoftwareLicense::calculateBillingPrice)
                .sum();
        return Math.round(sum * 100.0) / 100.0;
    }

    // Stream API: подсчёт количества подписок определённого тарифа
    public long countByTier(String tier) {
        return repository.findAll().stream()
                .filter(sub -> sub.getTier().equalsIgnoreCase(tier))
                .count();
    }

    // Stream API: группировка подписок по тарифам
    public Map<String, List<SoftwareLicense>> groupByTier() {
        return repository.findAll().stream()
                .collect(Collectors.groupingBy(SoftwareLicense::getTier));
    }

    public int getDatabaseSize() {
        return repository.count();
    }
}
