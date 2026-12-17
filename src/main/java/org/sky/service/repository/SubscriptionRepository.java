package org.sky.service.repository;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.sky.service.exception.DataAccessException;
import org.sky.service.model.CloudSync;
import org.sky.service.model.CorporateSubscription;
import org.sky.service.model.PromoCode;
import org.sky.service.model.SoftwareLicense;
import org.sky.service.model.UserSubscription;

@Slf4j
public class SubscriptionRepository {
    private static final String DEFAULT_USER = "sa";
    private static final String DEFAULT_PASSWORD = "";

    private static final String INSERT_SUBSCRIPTION_SQL = """
            INSERT INTO subscriptions (
                email, phone, owner_name, sub_type, plan_name, base_price,
                licenses_count, promo_code, promo_discount, promo_expiration_date, balance
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String INSERT_OPTION_SQL = """
            INSERT INTO subscription_options (subscription_email, option_name, option_price)
            VALUES (?, ?, ?)
            """;

    private static final String SELECT_BY_EMAIL_SQL = """
            SELECT email, phone, owner_name, sub_type, plan_name, base_price,
                   licenses_count, promo_code, promo_discount, promo_expiration_date, balance
            FROM subscriptions
            WHERE email = ?
            """;

    private static final String SELECT_ALL_SQL = """
            SELECT email, phone, owner_name, sub_type, plan_name, base_price,
                   licenses_count, promo_code, promo_discount, promo_expiration_date, balance
            FROM subscriptions
            ORDER BY email
            """;

    private static final String SELECT_OPTIONS_BY_EMAIL_SQL = """
            SELECT option_name, option_price
            FROM subscription_options
            WHERE subscription_email = ?
            ORDER BY id
            """;

    private static final String EXISTS_BY_EMAIL_SQL = "SELECT 1 FROM subscriptions WHERE email = ?";
    private static final String SELECT_BALANCE_BY_EMAIL_SQL = "SELECT balance FROM subscriptions WHERE email = ?";
    private static final String UPDATE_BALANCE_SQL = "UPDATE subscriptions SET balance = ? WHERE email = ?";
    private static final String COUNT_SUBSCRIPTIONS_SQL = "SELECT COUNT(*) FROM subscriptions";
    private static final String DELETE_ALL_OPTIONS_SQL = "DELETE FROM subscription_options";
    private static final String DELETE_ALL_SUBSCRIPTIONS_SQL = "DELETE FROM subscriptions";

    private final String jdbcUrl;
    private final String username;
    private final String password;

    public SubscriptionRepository(String jdbcUrl) {
        this(jdbcUrl, DEFAULT_USER, DEFAULT_PASSWORD);
    }

    public SubscriptionRepository(String jdbcUrl, String username, String password) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalArgumentException("JDBC URL не может быть пустым.");
        }
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
    }

    private Connection openConnection() throws SQLException {
        return DriverManager.getConnection(jdbcUrl, username, password);
    }

    public void initDatabase() {
        String schemaSql = loadSchemaSql();
        String[] statements = schemaSql.split(";");

        try (Connection conn = openConnection()) {
            for (String rawStatement : statements) {
                String sql = rawStatement.trim();
                if (sql.isEmpty()) {
                    continue;
                }
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.execute();
                }
            }
            log.info("База данных инициализирована по schema.sql ({})", jdbcUrl);
        } catch (SQLException e) {
            throw new DataAccessException("Ошибка при инициализации схемы базы данных", e);
        }
    }

    private String loadSchemaSql() {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("schema.sql")) {
            if (is == null) {
                throw new DataAccessException("Файл ресурсов schema.sql не найден в classpath.");
            }
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new DataAccessException("Не удалось прочитать файл schema.sql", e);
        }
    }

    public void save(String email, String phone, SoftwareLicense sub, double balance) {
        try (Connection conn = openConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(INSERT_SUBSCRIPTION_SQL)) {
                    ps.setString(1, email);
                    ps.setString(2, phone);
                    ps.setString(3, sub.getProductName());

                    if (sub instanceof CorporateSubscription corp) {
                        ps.setString(4, "CORPORATE");
                        ps.setInt(7, corp.getActiveLicensesCount());
                    } else {
                        ps.setString(4, "USER");
                        ps.setInt(7, 1);
                    }

                    ps.setString(5, sub.getTier());
                    ps.setDouble(6, sub.getBasePrice());

                    PromoCode promo = sub.getAppliedPromo();
                    if (promo != null) {
                        ps.setString(8, promo.getCode());
                        ps.setInt(9, promo.getDiscountPercent());
                        if (promo.getExpirationDate() != null) {
                            ps.setDate(10, Date.valueOf(promo.getExpirationDate()));
                        } else {
                            ps.setNull(10, Types.DATE);
                        }
                    } else {
                        ps.setNull(8, Types.VARCHAR);
                        ps.setNull(9, Types.INTEGER);
                        ps.setNull(10, Types.DATE);
                    }

                    ps.setDouble(11, balance);
                    ps.executeUpdate();
                }

                if (!sub.getAppliedOptions().isEmpty()) {
                    try (PreparedStatement optPs = conn.prepareStatement(INSERT_OPTION_SQL)) {
                        for (CloudSync option : sub.getAppliedOptions()) {
                            optPs.setString(1, email);
                            optPs.setString(2, option.getTitle());
                            optPs.setDouble(3, option.getBasePrice());
                            optPs.executeUpdate();
                        }
                    }
                }

                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new DataAccessException("Ошибка при сохранении подписки для email: " + email, e);
        }
    }

    public Optional<SoftwareLicense> findByEmail(String email) {
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(SELECT_BY_EMAIL_SQL)) {
            ps.setString(1, email);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                SoftwareLicense sub = mapRowToSubscription(rs, conn);
                return Optional.of(sub);
            }
        } catch (SQLException e) {
            throw new DataAccessException("Ошибка при поиске подписки по email: " + email, e);
        }
    }

    public List<SoftwareLicense> findAll() {
        List<SoftwareLicense> result = new ArrayList<>();
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(SELECT_ALL_SQL);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                result.add(mapRowToSubscription(rs, conn));
            }
            return result;
        } catch (SQLException e) {
            throw new DataAccessException("Ошибка при загрузке всех подписок из БД", e);
        }
    }

    public boolean existsByEmail(String email) {
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(EXISTS_BY_EMAIL_SQL)) {
            ps.setString(1, email);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new DataAccessException("Ошибка при проверке существования email: " + email, e);
        }
    }

    public Optional<Double> findBalanceByEmail(String email) {
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(SELECT_BALANCE_BY_EMAIL_SQL)) {
            ps.setString(1, email);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(rs.getDouble("balance"));
                }
                return Optional.empty();
            }
        } catch (SQLException e) {
            throw new DataAccessException("Ошибка при получении баланса для email: " + email, e);
        }
    }

    public void updateBalance(String email, double newBalance) {
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(UPDATE_BALANCE_SQL)) {
            ps.setDouble(1, newBalance);
            ps.setString(2, email);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new DataAccessException("Ошибка при обновлении баланса для email: " + email, e);
        }
    }

    public int count() {
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(COUNT_SUBSCRIPTIONS_SQL);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            throw new DataAccessException("Ошибка при подсчёте записей в БД", e);
        }
    }

    public void clearAll() {
        try (Connection conn = openConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement psOpt = conn.prepareStatement(DELETE_ALL_OPTIONS_SQL);
                 PreparedStatement psSub = conn.prepareStatement(DELETE_ALL_SUBSCRIPTIONS_SQL)) {
                psOpt.executeUpdate();
                psSub.executeUpdate();
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new DataAccessException("Ошибка при очистке таблиц БД", e);
        }
    }

    private SoftwareLicense mapRowToSubscription(ResultSet rs, Connection conn) throws SQLException {
        String email = rs.getString("email");
        String phone = rs.getString("phone");
        String ownerName = rs.getString("owner_name");
        String subType = rs.getString("sub_type");
        String planName = rs.getString("plan_name");
        double basePrice = rs.getDouble("base_price");
        int licensesCount = rs.getInt("licenses_count");

        SoftwareLicense sub;
        if ("CORPORATE".equalsIgnoreCase(subType)) {
            sub = new CorporateSubscription(ownerName, basePrice, planName, licensesCount);
        } else {
            sub = new UserSubscription(ownerName, basePrice, planName);
        }

        sub.setEmail(email);
        sub.setPhone(phone);

        String promoCode = rs.getString("promo_code");
        if (promoCode != null) {
            int discount = rs.getInt("promo_discount");
            Date sqlDate = rs.getDate("promo_expiration_date");
            LocalDate expirationDate = sqlDate != null ? sqlDate.toLocalDate() : null;
            sub.restorePromo(new PromoCode(promoCode, discount, expirationDate));
        }

        for (CloudSync option : loadOptionsByEmail(email, conn)) {
            sub.addOption(option);
        }

        return sub;
    }

    private List<CloudSync> loadOptionsByEmail(String email, Connection conn) throws SQLException {
        List<CloudSync> options = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SELECT_OPTIONS_BY_EMAIL_SQL)) {
            ps.setString(1, email);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    options.add(new CloudSync(
                            rs.getString("option_name"),
                            rs.getDouble("option_price")
                    ));
                }
            }
        }
        return options;
    }
}
