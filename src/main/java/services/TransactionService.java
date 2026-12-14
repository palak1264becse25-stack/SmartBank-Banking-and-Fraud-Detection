
package services;

import models.Account;
import models.Transaction;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

public class TransactionService {

    private List<Transaction> transactions;

    public TransactionService() {
        transactions = new ArrayList<>();
    }

    // Deposit money
    public void deposit(Account account, BigDecimal amount) {

        account.deposit(amount);

        Transaction transaction = new Transaction(
                "DEPOSIT",
                amount,
                account.getAccountNumber(),
                "SUCCESS"
        );

        transactions.add(transaction);

        System.out.println("Transaction recorded successfully!");
    }

    // Withdraw money
    public void withdraw(Account account, BigDecimal amount) {

        account.withdraw(amount);

        Transaction transaction = new Transaction(
                "WITHDRAWAL",
                amount,
                account.getAccountNumber(),
                "SUCCESS"
        );

        transactions.add(transaction);

        System.out.println("Transaction recorded successfully!");
    }

    // Transfer money
    public void transfer(Account sender,
                         Account receiver,
                         BigDecimal amount) {

        if (sender == receiver) {
            throw new IllegalArgumentException(
                    "Cannot transfer money to the same account."
            );
        }

        if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException(
                    "Transfer amount must be positive."
            );
        }

        if (sender.getBalance().compareTo(amount) < 0) {
            throw new IllegalStateException(
                    "Insufficient balance for transfer."
            );
        }

        sender.withdraw(amount);
        receiver.deposit(amount);

        Transaction transaction = new Transaction(
                "TRANSFER",
                amount,
                sender.getAccountNumber()
                        + " -> " + receiver.getAccountNumber(),
                "SUCCESS"
        );

        transactions.add(transaction);

        System.out.println("Money transferred successfully!");
    }

    // Display transaction history
    public void displayTransactionHistory() {

        System.out.println("\n===== TRANSACTION HISTORY =====");

        if (transactions.isEmpty()) {
            System.out.println("No transactions available.");
            return;
        }

        for (Transaction transaction : transactions) {
            transaction.displayTransaction();
        }
    }

    public List<Transaction> getTransactions() {
        return new ArrayList<>(transactions);
    }
}
