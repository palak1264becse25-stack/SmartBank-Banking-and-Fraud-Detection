# SmartBank Advanced Joint Accounts

This module adds a separate Joint Accounts workspace while preserving the existing individual-account pages.

## Database migration

The original `database/joint_accounts_migration.sql` creates the joint-account tables and adds `accounts.operating_instruction`. If that migration was already run, run the new follow-on migration once:

```bash
mysql -u YOUR_MYSQL_USER -p bank_db < database/joint_accounts_advanced_migration.sql
```

It creates the append-only `joint_account_activity` audit table. The migration is safe to rerun.

## Features

- Create a joint account and invite a second registered SmartBank user by email.
- Invitee can accept or reject. A pending holder cannot access the account.
- Exactly two active holders are allowed. A primary holder can remove the second holder and invite a replacement when only one active holder remains.
- `EITHER_OR_SURVIVOR`: either active holder can use the existing deposit, withdrawal and transfer flows.
- `JOINTLY`: deposit, withdrawal, transfer and goal-related debits are blocked in the ordinary banking routes. A transaction submitted in the Joint Accounts workspace stays pending until the other active holder approves it.
- Approval and rejection decisions, invitations, holder changes and transaction status transitions are recorded in `joint_account_activity`.
- Active membership is rechecked in database transactions. A removed holder cannot see or operate the account through the normal account-list path.

## Run

Use the existing `run-web.sh` launcher after the database migration is applied. The application still serves at `http://localhost:8080` by default. Keep the terminal process running while using the site.

## Important scope notes

- This is an academic project simulation, not a production banking or legal survivorship implementation.
- The application models the `EITHER_OR_SURVIVOR` and `JOINTLY` operating instructions only; it does not implement death, inheritance, legal survivorship, or regulatory workflows.
- The Java sources were compile-checked with Java 21 in this build environment. The project launcher in your environment targets Java 25. Database integration and real two-user end-to-end flows still need to be exercised against your local MySQL instance.
