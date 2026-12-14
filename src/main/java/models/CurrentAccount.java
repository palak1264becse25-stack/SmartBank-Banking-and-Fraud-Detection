
package models;

import java.math.BigDecimal;

public class CurrentAccount extends Account {

    private BigDecimal monthlyMaintenanceFee;

    public CurrentAccount(String accountNumber,
                          user accountHolder,
                          BigDecimal initialBalance,
                          BigDecimal monthlyMaintenanceFee) {

        super(accountNumber, accountHolder, initialBalance);

        if (monthlyMaintenanceFee.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException(
                    "Maintenance fee cannot be negative."
            );
        }

        this.monthlyMaintenanceFee = monthlyMaintenanceFee;
    }

    @Override
    public String getAccountType() {
        return "Current Account";
    }

    public BigDecimal getMonthlyMaintenanceFee() {
        return monthlyMaintenanceFee;
    }

    @Override
    public void displayAccountDetails() {
        super.displayAccountDetails();

        System.out.println("Account Type: " + getAccountType());
        System.out.println("Monthly Maintenance Fee: ₹"
                + monthlyMaintenanceFee);
    }
}
