
package models;

import java.math.BigDecimal;
import java.math.RoundingMode;

public class SavingsAccount extends Account {

    private BigDecimal annualInterestRate;

    public SavingsAccount(String accountNumber,
                          user accountHolder,
                          BigDecimal initialBalance,
                          BigDecimal annualInterestRate) {

        super(accountNumber, accountHolder, initialBalance);

        if (annualInterestRate.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException(
                    "Interest rate cannot be negative."
            );
        }

        this.annualInterestRate = annualInterestRate;
    }

    @Override
    public String getAccountType() {
        return "Savings Account";
    }

    public BigDecimal calculateMonthlyInterest() {

        return getBalance()
                .multiply(annualInterestRate)
                .divide(new BigDecimal("1200"), 2,
                        RoundingMode.HALF_UP);
    }

    @Override
    public void displayAccountDetails() {
        super.displayAccountDetails();

        System.out.println("Account Type: " + getAccountType());
        System.out.println("Monthly Interest: ₹"
                + calculateMonthlyInterest());
    }
}
