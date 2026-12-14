
package models;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

public class Transaction {

    private String transactionId;
    private String transactionType;
    private BigDecimal amount;
    private String accountNumber;
    private LocalDateTime timestamp;
    private String status;

    public Transaction(String transactionType,
                       BigDecimal amount,
                       String accountNumber,
                       String status) {

        this.transactionId = UUID.randomUUID()
                .toString().substring(0, 8).toUpperCase();

        this.transactionType = transactionType;
        this.amount = amount;
        this.accountNumber = accountNumber;
        this.timestamp = LocalDateTime.now();
        this.status = status;
    }

    public String getTransactionId() {
        return transactionId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getTransactionType() {
        return transactionType;
    }

    public String getStatus() {
        return status;
    }

    public void displayTransaction() {

        DateTimeFormatter formatter =
                DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm:ss");

        System.out.println("\n===== TRANSACTION RECEIPT =====");

        System.out.println("Transaction ID: " + transactionId);
        System.out.println("Transaction Type: " + transactionType);
        System.out.println("Account Number: " + accountNumber);
        System.out.println("Amount: ₹" + amount);
        System.out.println("Date & Time: "
                + timestamp.format(formatter));
        System.out.println("Status: " + status);

        System.out.println("===============================");
    }
}
