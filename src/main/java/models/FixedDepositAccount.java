
package models;

import java.math.BigDecimal;
import java.math.RoundingMode;

public class FixedDepositAccount extends Account {

    private BigDecimal annualInterestRate;
    private int tenureInMonths;

    public FixedDepositAccount(
            String accountNumber,
            user accountHolder,
            BigDecimal initialBalance,
            BigDecimal annualInterestRate,
            int tenureInMonths) {

        super(accountNumber, accountHolder, initialBalance);

        if (annualInterestRate.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException(
                    "Interest rate cannot be negative."
            );
        }

        if (tenureInMonths <= 0) {
            throw new IllegalArgumentException(
                    "Tenure must be greater than zero."
            );
        }

        this.annualInterestRate = annualInterestRate;
        this.tenureInMonths = tenureInMonths;
    }

    public BigDecimal calculateMaturityAmount() {

        BigDecimal interest = getBalance()
                .multiply(annualInterestRate)
                .multiply(BigDecimal.valueOf(tenureInMonths))
                .divide(
                        BigDecimal.valueOf(1200),
                        2,
                        RoundingMode.HALF_UP
                );

        return getBalance().add(interest);
    }

    @Override
    public String getAccountType() {
        return "Fixed Deposit Account";
    }

    @Override
    public void displayAccountDetails() {

        super.displayAccountDetails();

        System.out.println("Annual Interest Rate: "
                + annualInterestRate + "%");

        System.out.println("Tenure: "
                + tenureInMonths + " months");

        System.out.println("Maturity Amount: "
                + calculateMaturityAmount());
    }
}
