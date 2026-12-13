USE bank_db;

-- Safe follow-on migration for the advanced joint-account activity dashboard.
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
