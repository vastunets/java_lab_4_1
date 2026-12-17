CREATE TABLE IF NOT EXISTS subscriptions (
    email VARCHAR(255) PRIMARY KEY,
    phone VARCHAR(32) NOT NULL,
    owner_name VARCHAR(255) NOT NULL,
    sub_type VARCHAR(32) NOT NULL,
    plan_name VARCHAR(64) NOT NULL,
    base_price DOUBLE NOT NULL,
    licenses_count INT NOT NULL DEFAULT 1,
    promo_code VARCHAR(64),
    promo_discount INT,
    promo_expiration_date DATE,
    balance DOUBLE NOT NULL DEFAULT 0.0
);

CREATE TABLE IF NOT EXISTS subscription_options (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    subscription_email VARCHAR(255) NOT NULL,
    option_name VARCHAR(255) NOT NULL,
    option_price DOUBLE NOT NULL,
    CONSTRAINT fk_subscription_options_email
        FOREIGN KEY (subscription_email)
        REFERENCES subscriptions(email)
        ON DELETE CASCADE
);
