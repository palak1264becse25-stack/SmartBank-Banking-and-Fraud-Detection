-- ====================================================================
-- SmartBank Integrated Database Schema
-- Database: bank_db
-- ====================================================================

CREATE DATABASE IF NOT EXISTS bank_db;
USE bank_db;

-- 1. Users Table (Persistent Authentication & Profiles)
CREATE TABLE IF NOT EXISTS users (
    user_id INT AUTO_INCREMENT PRIMARY KEY,
    full_name VARCHAR(100) NOT NULL,
    email VARCHAR(120) NOT NULL UNIQUE,
    phone VARCHAR(20) NOT NULL,
    username VARCHAR(50) NOT NULL UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    salt VARCHAR(255) NOT NULL,
    primary_account_number VARCHAR(20) NOT NULL,
    role VARCHAR(20) NOT NULL DEFAULT 'CUSTOMER',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 2. Accounts Table
CREATE TABLE IF NOT EXISTS accounts (
    account_number VARCHAR(20) PRIMARY KEY,
    account_holder_name VARCHAR(100) NOT NULL,
    user_id INT NULL,
    account_type VARCHAR(50) NOT NULL DEFAULT 'Savings', -- e.g., 'Savings', 'Checking', 'Fixed Deposit'
    balance DECIMAL(15, 2) NOT NULL DEFAULT 0.00,
    interest_rate DECIMAL(5, 2) NOT NULL DEFAULT 0.00,
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',       -- e.g., 'ACTIVE', 'FROZEN', 'INACTIVE', 'SUSPENDED'
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 3. Transactions Table
CREATE TABLE IF NOT EXISTS transactions (
    transaction_id VARCHAR(50) PRIMARY KEY,
    account_number VARCHAR(20) NOT NULL,
    transaction_type VARCHAR(30) NOT NULL,              -- 'DEPOSIT', 'WITHDRAWAL', 'TRANSFER_DEBIT', 'TRANSFER_CREDIT', 'GOAL_CONTRIBUTION', 'GOAL_WITHDRAWAL'
    amount DECIMAL(15, 2) NOT NULL,
    date_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    status VARCHAR(20) NOT NULL,                        -- 'SUCCESS', 'FAILED'
    reference_account VARCHAR(20) NULL,                 -- Counterparty account (e.g. recipient/sender in transfer)
    description VARCHAR(255) NULL,
    FOREIGN KEY (account_number) REFERENCES accounts(account_number) ON DELETE CASCADE
);

-- 4. Beneficiaries (Saved Payees) Table
CREATE TABLE IF NOT EXISTS beneficiaries (
    beneficiary_id INT AUTO_INCREMENT PRIMARY KEY,
    user_id INT NOT NULL,
    nickname VARCHAR(80) NOT NULL,
    account_number VARCHAR(20) NOT NULL,
    bank_name VARCHAR(80) NOT NULL DEFAULT 'SmartBank',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uq_user_beneficiary (user_id, account_number),
    FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE CASCADE
);

-- 5. Savings Goals / Pots Table
CREATE TABLE IF NOT EXISTS savings_goals (
    goal_id INT AUTO_INCREMENT PRIMARY KEY,
    user_id INT NOT NULL,
    account_number VARCHAR(20) NOT NULL,
    title VARCHAR(100) NOT NULL,
    target_amount DECIMAL(15, 2) NOT NULL,
    current_amount DECIMAL(15, 2) NOT NULL DEFAULT 0.00,
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE CASCADE,
    FOREIGN KEY (account_number) REFERENCES accounts(account_number) ON DELETE CASCADE
);

-- 6. Fraud Alerts & Audit History Tables
CREATE TABLE IF NOT EXISTS fraud_alerts (
    alert_id VARCHAR(30) PRIMARY KEY,
    transaction_id VARCHAR(60) NOT NULL UNIQUE,
    account_number VARCHAR(20) NOT NULL,
    amount DECIMAL(15, 2) NOT NULL,
    transaction_time TIMESTAMP NOT NULL,
    reasons TEXT NOT NULL,
    risk_score INT NOT NULL,
    status VARCHAR(30) NOT NULL DEFAULT 'FLAGGED',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS fraud_alert_history (
    history_id INT AUTO_INCREMENT PRIMARY KEY,
    alert_id VARCHAR(30) NOT NULL,
    status VARCHAR(30) NOT NULL,
    changed_at TIMESTAMP NOT NULL,
    changed_by VARCHAR(100) NOT NULL,
    note VARCHAR(255) NULL,
    FOREIGN KEY (alert_id) REFERENCES fraud_alerts(alert_id) ON DELETE CASCADE
);

-- 7. Sample Seed Accounts for Testing (preserved safely)
INSERT IGNORE INTO accounts (account_number, account_holder_name, account_type, balance, status)
VALUES 
    ('1001', 'Alice Smith', 'Savings', 5000.00, 'ACTIVE'),
    ('1002', 'Bob Johnson', 'Checking', 2500.00, 'ACTIVE'),
    ('1003', 'Charlie Davis', 'Savings', 1200.00, 'ACTIVE');
