
USE bank_db;

-- 1. Add operating instruction to existing accounts.
SET @column_exists = (
    SELECT COUNT(*)
    FROM INFORMATION_SCHEMA.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'accounts'
      AND COLUMN_NAME = 'operating_instruction'
);

SET @migration_sql = IF(
    @column_exists = 0,
    'ALTER TABLE accounts ADD COLUMN operating_instruction VARCHAR(30) NOT NULL DEFAULT ''EITHER_OR_SURVIVOR''',
    'SELECT ''operating_instruction already exists'' AS migration_status'
);

PREPARE migration_stmt FROM @migration_sql;
EXECUTE migration_stmt;
DEALLOCATE PREPARE migration_stmt;

-- 2. Store account holders.
CREATE TABLE IF NOT EXISTS account_holders (
    account_number VARCHAR(20) NOT NULL,
    user_id INT NOT NULL,
    holder_role VARCHAR(20) NOT NULL DEFAULT 'JOINT',
    holder_status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
    joined_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (account_number, user_id),
    FOREIGN KEY (account_number)
        REFERENCES accounts(account_number) ON DELETE CASCADE,
    FOREIGN KEY (user_id)
        REFERENCES users(user_id) ON DELETE CASCADE
);

-- 3. Store joint account invitations.
CREATE TABLE IF NOT EXISTS joint_account_requests (
    request_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    account_number VARCHAR(20) NOT NULL,
    inviter_user_id INT NOT NULL,
    invitee_user_id INT NOT NULL,
    operating_instruction VARCHAR(30) NOT NULL,
    request_status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    responded_at TIMESTAMP NULL,
    FOREIGN KEY (account_number)
        REFERENCES accounts(account_number) ON DELETE CASCADE,
    FOREIGN KEY (inviter_user_id)
        REFERENCES users(user_id) ON DELETE CASCADE,
    FOREIGN KEY (invitee_user_id)
        REFERENCES users(user_id) ON DELETE CASCADE
);

-- 4. Store proposed joint transactions.
CREATE TABLE IF NOT EXISTS joint_transaction_requests (
    request_id VARCHAR(50) PRIMARY KEY,
    account_number VARCHAR(20) NOT NULL,
    initiator_user_id INT NOT NULL,
    transaction_type VARCHAR(30) NOT NULL,
    recipient_account VARCHAR(20) NULL,
    amount DECIMAL(15,2) NOT NULL,
    description VARCHAR(255),
    request_status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    completed_at TIMESTAMP NULL,
    FOREIGN KEY (account_number)
        REFERENCES accounts(account_number) ON DELETE CASCADE,
    FOREIGN KEY (initiator_user_id)
        REFERENCES users(user_id) ON DELETE CASCADE
);

-- 5. Store individual approvals.
CREATE TABLE IF NOT EXISTS joint_transaction_approvals (
    request_id VARCHAR(50) NOT NULL,
    user_id INT NOT NULL,
    approval_status VARCHAR(20) NOT NULL,
    comments VARCHAR(255),
    responded_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (request_id, user_id),
    FOREIGN KEY (request_id)
        REFERENCES joint_transaction_requests(request_id) ON DELETE CASCADE,
    FOREIGN KEY (user_id)
        REFERENCES users(user_id) ON DELETE CASCADE
);

-- 6. Migrate existing account ownership.
INSERT IGNORE INTO account_holders
    (account_number, user_id, holder_role, holder_status)
SELECT account_number, user_id, 'PRIMARY', 'ACTIVE'
FROM accounts
WHERE user_id IS NOT NULL;

-- 7. Recover primary account ownership from user records.
INSERT IGNORE INTO account_holders
    (account_number, user_id, holder_role, holder_status)
SELECT a.account_number, u.user_id, 'PRIMARY', 'ACTIVE'
FROM users u
JOIN accounts a
    ON a.account_number = u.primary_account_number
WHERE a.user_id IS NULL OR a.user_id = u.user_id;

-- 8. Verify migration.
SELECT 'Account holders' AS table_name, COUNT(*) AS total
FROM account_holders
UNION ALL
SELECT 'Joint invitations', COUNT(*)
FROM joint_account_requests
UNION ALL
SELECT 'Joint transaction requests', COUNT(*)
FROM joint_transaction_requests
UNION ALL
SELECT 'Joint transaction approvals', COUNT(*)
FROM joint_transaction_approvals;


-- 9. Append-only audit trail for joint-account activity (safe to rerun).
CREATE TABLE IF NOT EXISTS joint_account_activity (
    activity_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    account_number VARCHAR(20) NOT NULL,
    actor_user_id INT NOT NULL,
    action VARCHAR(60) NOT NULL,
    details VARCHAR(500) NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_joint_activity_account_time (account_number, created_at),
    FOREIGN KEY (account_number) REFERENCES accounts(account_number) ON DELETE CASCADE,
    FOREIGN KEY (actor_user_id) REFERENCES users(user_id) ON DELETE CASCADE
);
