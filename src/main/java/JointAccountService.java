import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.sql.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Joint-account workflows. All membership and mandate checks are enforced server-side. */
public class JointAccountService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public Map<String,Object> dashboard(User user) throws SQLException {
        Map<String,Object> out = new LinkedHashMap<>();
        List<Map<String,Object>> accounts = new ArrayList<>();
        String sql = "SELECT a.account_number,a.account_holder_name,a.account_type,a.balance,a.status,a.operating_instruction,a.created_at " +
                "FROM accounts a JOIN account_holders h ON h.account_number=a.account_number " +
                "WHERE h.user_id=? AND h.holder_status='ACTIVE' ORDER BY a.created_at DESC";
        try(Connection c=DatabaseConnection.getConnection(); PreparedStatement p=c.prepareStatement(sql)) {
            p.setInt(1,user.getUserId()); try(ResultSet r=p.executeQuery()) { while(r.next()) {
                Map<String,Object> a=new LinkedHashMap<>(); String n=r.getString("account_number");
                a.put("accountNumber",n); a.put("maskedNumber",UserAuthentication.maskAccountNumber(n));
                a.put("accountHolderName",r.getString("account_holder_name")); a.put("accountType",r.getString("account_type"));
                a.put("balance",r.getBigDecimal("balance")); a.put("status",r.getString("status"));
                a.put("operatingInstruction",r.getString("operating_instruction"));
                Timestamp t=r.getTimestamp("created_at"); a.put("createdAt",t==null?"":t.toLocalDateTime().format(FMT));
                a.put("holders",holders(c,n)); accounts.add(a);
            }}
        }
        out.put("accounts",accounts); out.put("invitations",invitations(user.getUserId()));
        out.put("pendingApprovals",pendingApprovals(user.getUserId()));
        out.put("activity",activity(user.getUserId()));
        return out;
    }

    public Map<String,Object> createJointAccount(User user,String email,String accountType,String mandate,double opening) throws SQLException {
        String cleanEmail=req(email,"Invitee email").toLowerCase(Locale.ROOT);
        String instruction=normalizeMandate(mandate);
        if(!Double.isFinite(opening)||opening<0) throw new IllegalArgumentException("Opening deposit must be zero or greater.");
        String type=(accountType==null||accountType.isBlank())?"Savings":accountType.trim();
        if(!Set.of("Savings","Checking","Fixed Deposit","Current").contains(type)) throw new IllegalArgumentException("Select a valid account type.");
        String number="SB"+String.format("%010d",RANDOM.nextInt(1_000_000_000));
        try(Connection c=DatabaseConnection.getConnection()) {
            c.setAutoCommit(false);
            try {
                int invitee; String inviteeName;
                try(PreparedStatement p=c.prepareStatement("SELECT user_id,full_name FROM users WHERE LOWER(email)=?")) {
                    p.setString(1,cleanEmail); try(ResultSet r=p.executeQuery()){if(!r.next()) throw new IllegalArgumentException("No SmartBank user is registered with that email."); invitee=r.getInt(1); inviteeName=r.getString(2);}
                }
                if(invitee==user.getUserId()) throw new IllegalArgumentException("You cannot invite yourself.");
                BigDecimal rate=switch(type){case "Savings"->new BigDecimal("3.50");case "Checking"->new BigDecimal("0.50");case "Fixed Deposit"->new BigDecimal("6.80");default->new BigDecimal("2.50");};
                try(PreparedStatement p=c.prepareStatement("INSERT INTO accounts(account_number,account_holder_name,user_id,account_type,balance,interest_rate,status,operating_instruction) VALUES(?,?,?,?,?,?, 'ACTIVE',?)")) {
                    p.setString(1,number); p.setString(2,user.getFullName()+" & "+inviteeName); p.setInt(3,user.getUserId()); p.setString(4,type); p.setBigDecimal(5,BigDecimal.valueOf(opening).setScale(2,RoundingMode.HALF_UP)); p.setBigDecimal(6,rate); p.setString(7,instruction); p.executeUpdate();
                }
                try(PreparedStatement p=c.prepareStatement("INSERT INTO account_holders(account_number,user_id,holder_role,holder_status) VALUES(?,?,'PRIMARY','ACTIVE'),(?,?,'JOINT','PENDING')")) {
                    p.setString(1,number);p.setInt(2,user.getUserId());p.setString(3,number);p.setInt(4,invitee);p.executeUpdate();
                }
                try(PreparedStatement p=c.prepareStatement("INSERT INTO joint_account_requests(account_number,inviter_user_id,invitee_user_id,operating_instruction,request_status) VALUES(?,?,?,?,'PENDING')")) {
                    p.setString(1,number);p.setInt(2,user.getUserId());p.setInt(3,invitee);p.setString(4,instruction);p.executeUpdate();
                }
                if(opening>0) insertTxn(c,"JDEP",number,"DEPOSIT",opening,null,"Joint account opening deposit");
                audit(c,user.getUserId(),number,"JOINT_ACCOUNT_CREATED","Invitation sent to "+cleanEmail);
                c.commit();
            } catch(Exception e){c.rollback(); if(e instanceof SQLException se) throw se; if(e instanceof RuntimeException re) throw re; throw new SQLException(e);}
            finally{c.setAutoCommit(true);}
        }
        return Map.of("accountNumber",number,"message","Joint account created. The invited holder must accept before the account becomes jointly accessible.");
    }

    public Map<String,Object> inviteReplacementHolder(User user,String account,String email) throws SQLException {
        String acc=req(account,"Account number"), cleanEmail=req(email,"Invitee email").toLowerCase(Locale.ROOT);
        try(Connection c=DatabaseConnection.getConnection()){c.setAutoCommit(false);try {
            int invitee; try(PreparedStatement p=c.prepareStatement("SELECT user_id FROM users WHERE LOWER(email)=?")){p.setString(1,cleanEmail);try(ResultSet r=p.executeQuery()){if(!r.next())throw new IllegalArgumentException("No SmartBank user is registered with that email.");invitee=r.getInt(1);}}
            if(invitee==user.getUserId())throw new IllegalArgumentException("You cannot invite yourself.");
            String mandate=activeMandate(c,acc,user.getUserId());
            try(PreparedStatement p=c.prepareStatement("SELECT holder_role FROM account_holders WHERE account_number=? AND user_id=? AND holder_status='ACTIVE' FOR UPDATE")){p.setString(1,acc);p.setInt(2,user.getUserId());try(ResultSet r=p.executeQuery()){if(!r.next()||!r.getString(1).equals("PRIMARY"))throw new SecurityException("Only the primary holder can invite a replacement holder.");}}
            int active=0;try(PreparedStatement p=c.prepareStatement("SELECT user_id FROM account_holders WHERE account_number=? AND holder_status='ACTIVE' FOR UPDATE")){p.setString(1,acc);try(ResultSet r=p.executeQuery()){while(r.next())active++;}}
            if(active!=1)throw new IllegalStateException("A replacement invitation is available only when the account has one active holder.");
            try(PreparedStatement p=c.prepareStatement("SELECT COUNT(*) FROM joint_account_requests WHERE account_number=? AND request_status='PENDING'")){p.setString(1,acc);try(ResultSet r=p.executeQuery()){r.next();if(r.getInt(1)>0)throw new IllegalStateException("A holder invitation is already pending for this account.");}}
            try(PreparedStatement p=c.prepareStatement("INSERT INTO account_holders(account_number,user_id,holder_role,holder_status) VALUES(?,?,'JOINT','PENDING') ON DUPLICATE KEY UPDATE holder_role='JOINT',holder_status='PENDING'")){p.setString(1,acc);p.setInt(2,invitee);p.executeUpdate();}
            try(PreparedStatement p=c.prepareStatement("INSERT INTO joint_account_requests(account_number,inviter_user_id,invitee_user_id,operating_instruction,request_status) VALUES(?,?,?,?,'PENDING')")){p.setString(1,acc);p.setInt(2,user.getUserId());p.setInt(3,invitee);p.setString(4,mandate);p.executeUpdate();}
            audit(c,user.getUserId(),acc,"REPLACEMENT_INVITATION_SENT",cleanEmail);c.commit();return Map.of("message","Replacement holder invitation sent.");
        }catch(Exception e){c.rollback();if(e instanceof SQLException se)throw se;if(e instanceof RuntimeException re)throw re;throw new SQLException(e);}finally{c.setAutoCommit(true);}}
    }

    public Map<String,Object> respondInvitation(User user,long requestId,String decision) throws SQLException {
        String d=req(decision,"Decision").toUpperCase(Locale.ROOT); if(!d.equals("ACCEPTED")&&!d.equals("REJECTED")) throw new IllegalArgumentException("Decision must be ACCEPTED or REJECTED.");
        try(Connection c=DatabaseConnection.getConnection()) { c.setAutoCommit(false); try {
            String account; try(PreparedStatement p=c.prepareStatement("SELECT account_number FROM joint_account_requests WHERE request_id=? AND invitee_user_id=? AND request_status='PENDING' FOR UPDATE")){p.setLong(1,requestId);p.setInt(2,user.getUserId());try(ResultSet r=p.executeQuery()){if(!r.next())throw new SecurityException("Invitation not found or no longer pending.");account=r.getString(1);}}
            lock(c,account);
            if(d.equals("ACCEPTED")){int active=0;try(PreparedStatement p=c.prepareStatement("SELECT user_id FROM account_holders WHERE account_number=? AND holder_status='ACTIVE' FOR UPDATE")){p.setString(1,account);try(ResultSet r=p.executeQuery()){while(r.next())active++;}}if(active>=2)throw new IllegalStateException("This account already has two active holders. The invitation cannot be accepted.");}
            try(PreparedStatement p=c.prepareStatement("UPDATE joint_account_requests SET request_status=?,responded_at=CURRENT_TIMESTAMP WHERE request_id=?")){p.setString(1,d);p.setLong(2,requestId);p.executeUpdate();}
            try(PreparedStatement p=c.prepareStatement("UPDATE account_holders SET holder_status=? WHERE account_number=? AND user_id=? AND holder_status='PENDING'")){p.setString(1,d.equals("ACCEPTED")?"ACTIVE":"REMOVED");p.setString(2,account);p.setInt(3,user.getUserId());p.executeUpdate();}
            audit(c,user.getUserId(),account,"INVITATION_"+d,"Joint account invitation response"); c.commit();
            return Map.of("message",d.equals("ACCEPTED")?"Joint account invitation accepted.":"Invitation rejected.");
        }catch(Exception e){c.rollback();if(e instanceof SQLException se)throw se;if(e instanceof RuntimeException re)throw re;throw new SQLException(e);}finally{c.setAutoCommit(true);}}
    }

    public Map<String,Object> submitTransaction(User user,String account,String type,String recipient,double amount,String description) throws SQLException {
        String acc=req(account,"Account number"); String t=req(type,"Transaction type").toUpperCase(Locale.ROOT);
        if(!Set.of("DEPOSIT","WITHDRAWAL","TRANSFER").contains(t)) throw new IllegalArgumentException("Unsupported joint transaction type.");
        if(!Double.isFinite(amount)||amount<=0) throw new IllegalArgumentException("Amount must be greater than zero.");
        if(t.equals("TRANSFER")) { req(recipient,"Recipient account"); if(acc.equalsIgnoreCase(recipient.trim())) throw new IllegalArgumentException("Sender and recipient accounts must be different."); }
        try(Connection c=DatabaseConnection.getConnection()) { c.setAutoCommit(false); try {
            String mandate=activeMandate(c,acc,user.getUserId());
            String status;
            String id="JTR-"+UUID.randomUUID().toString().replace("-","").substring(0,18).toUpperCase(Locale.ROOT);
            if(mandate.equals("EITHER_OR_SURVIVOR")) {
                execute(c,user.getUserId(),acc,t,recipient,amount,description); status="COMPLETED";
                try(PreparedStatement p=c.prepareStatement("INSERT INTO joint_transaction_requests(request_id,account_number,initiator_user_id,transaction_type,recipient_account,amount,description,request_status,completed_at) VALUES(?,?,?,?,?,?,?,'COMPLETED',CURRENT_TIMESTAMP)")){bindRequest(p,id,acc,user.getUserId(),t,recipient,amount,description);p.executeUpdate();}
            } else {
                try(PreparedStatement p=c.prepareStatement("INSERT INTO joint_transaction_requests(request_id,account_number,initiator_user_id,transaction_type,recipient_account,amount,description,request_status) VALUES(?,?,?,?,?,?,?,'PENDING')")){bindRequest(p,id,acc,user.getUserId(),t,recipient,amount,description);p.executeUpdate();}
                try(PreparedStatement p=c.prepareStatement("INSERT INTO joint_transaction_approvals(request_id,user_id,approval_status,comments) VALUES(?,?,'APPROVED','Initiated by holder')")){p.setString(1,id);p.setInt(2,user.getUserId());p.executeUpdate();}
                status="PENDING_APPROVAL";
            }
            audit(c,user.getUserId(),acc,"TRANSACTION_"+status,id); c.commit();
            return Map.of("requestId",id,"status",status,"message",status.equals("COMPLETED")?"Transaction completed.":"Transaction submitted. The other holder must approve it.");
        }catch(Exception e){c.rollback();if(e instanceof SQLException se)throw se;if(e instanceof RuntimeException re)throw re;throw new SQLException(e);}finally{c.setAutoCommit(true);}}
    }

    public Map<String,Object> decideTransaction(User user,String requestId,String decision,String comments) throws SQLException {
        String d=req(decision,"Decision").toUpperCase(Locale.ROOT); if(!d.equals("APPROVED")&&!d.equals("REJECTED"))throw new IllegalArgumentException("Decision must be APPROVED or REJECTED.");
        try(Connection c=DatabaseConnection.getConnection()) {c.setAutoCommit(false);try {
            String account,initiator,type,recipient,description; double amount; String status;
            try(PreparedStatement p=c.prepareStatement("SELECT account_number,initiator_user_id,transaction_type,recipient_account,amount,description,request_status FROM joint_transaction_requests WHERE request_id=? FOR UPDATE")){p.setString(1,requestId);try(ResultSet r=p.executeQuery()){if(!r.next())throw new IllegalArgumentException("Transaction request not found.");account=r.getString(1);initiator=r.getString(2);type=r.getString(3);recipient=r.getString(4);amount=r.getDouble(5);description=r.getString(6);status=r.getString(7);}}
            if(!status.equals("PENDING"))throw new IllegalStateException("This request has already been processed.");
            String mandate=activeMandate(c,account,user.getUserId());
            if(!"JOINTLY".equals(mandate))throw new IllegalStateException("This transaction no longer requires joint approval.");
            if(Integer.parseInt(initiator)==user.getUserId())throw new SecurityException("A different active holder must approve this transaction.");
            boolean initiatorActive=false; int activeCount=0;
            try(PreparedStatement p=c.prepareStatement("SELECT user_id FROM account_holders WHERE account_number=? AND holder_status='ACTIVE' FOR UPDATE")){p.setString(1,account);try(ResultSet r=p.executeQuery()){while(r.next()){activeCount++;if(r.getInt(1)==Integer.parseInt(initiator))initiatorActive=true;}}}
            if(activeCount!=2||!initiatorActive)throw new IllegalStateException("Both original holders must still be active to approve this transaction.");
            try(PreparedStatement p=c.prepareStatement("INSERT INTO joint_transaction_approvals(request_id,user_id,approval_status,comments) VALUES(?,?,?,?)")){p.setString(1,requestId);p.setInt(2,user.getUserId());p.setString(3,d);p.setString(4,comments);p.executeUpdate();}
            if(d.equals("REJECTED")) status="REJECTED"; else {
                int approvals; try(PreparedStatement p=c.prepareStatement("SELECT COUNT(DISTINCT user_id) FROM joint_transaction_approvals WHERE request_id=? AND approval_status='APPROVED'")){p.setString(1,requestId);try(ResultSet r=p.executeQuery()){r.next();approvals=r.getInt(1);}}
                if(approvals>=2){execute(c,user.getUserId(),account,type,recipient,amount,description);status="COMPLETED";} else status="PENDING";
            }
            try(PreparedStatement p=c.prepareStatement("UPDATE joint_transaction_requests SET request_status=?,completed_at=IF(? IN ('COMPLETED','REJECTED'),CURRENT_TIMESTAMP,NULL) WHERE request_id=?")){p.setString(1,status);p.setString(2,status);p.setString(3,requestId);p.executeUpdate();}
            audit(c,user.getUserId(),account,"TRANSACTION_"+status,requestId);c.commit();return Map.of("status",status,"message",status.equals("COMPLETED")?"Both holders approved. Transaction completed.":status.equals("REJECTED")?"Transaction rejected.":"Approval recorded.");
        }catch(Exception e){c.rollback();if(e instanceof SQLException se)throw se;if(e instanceof RuntimeException re)throw re;throw new SQLException(e);}finally{c.setAutoCommit(true);}}
    }

    public void removeHolder(User user,String account,int holderId) throws SQLException {
        try(Connection c=DatabaseConnection.getConnection()){c.setAutoCommit(false);try {
            activeMandate(c,account,user.getUserId()); if(holderId==user.getUserId())throw new IllegalArgumentException("You cannot remove yourself from the account.");
            try(PreparedStatement p=c.prepareStatement("SELECT holder_role FROM account_holders WHERE account_number=? AND user_id=? AND holder_status='ACTIVE' FOR UPDATE")){p.setString(1,account);p.setInt(2,user.getUserId());try(ResultSet r=p.executeQuery()){if(!r.next()||!r.getString(1).equals("PRIMARY"))throw new SecurityException("Only the primary holder can remove the second holder.");}}
            int activeCount=0;try(PreparedStatement p=c.prepareStatement("SELECT user_id FROM account_holders WHERE account_number=? AND holder_status='ACTIVE' FOR UPDATE")){p.setString(1,account);try(ResultSet r=p.executeQuery()){while(r.next())activeCount++;}}
            if(activeCount!=2)throw new IllegalStateException("Only a two-holder active joint account can be changed here.");
            try(PreparedStatement p=c.prepareStatement("UPDATE account_holders SET holder_status='REMOVED' WHERE account_number=? AND user_id=? AND holder_status='ACTIVE'")){p.setString(1,account);p.setInt(2,holderId);if(p.executeUpdate()!=1)throw new IllegalArgumentException("Active holder not found.");}
            try(PreparedStatement p=c.prepareStatement("UPDATE joint_transaction_requests SET request_status='REJECTED',completed_at=CURRENT_TIMESTAMP WHERE account_number=? AND request_status='PENDING'")){p.setString(1,account);p.executeUpdate();}
            try(PreparedStatement p=c.prepareStatement("UPDATE joint_account_requests SET request_status='REJECTED',responded_at=CURRENT_TIMESTAMP WHERE account_number=? AND request_status='PENDING'")){p.setString(1,account);p.executeUpdate();}
            try(PreparedStatement p=c.prepareStatement("UPDATE account_holders SET holder_status='REMOVED' WHERE account_number=? AND holder_status='PENDING'")){p.setString(1,account);p.executeUpdate();}
            audit(c,user.getUserId(),account,"HOLDER_REMOVED","Holder user id "+holderId);c.commit();
        }catch(Exception e){c.rollback();if(e instanceof SQLException se)throw se;if(e instanceof RuntimeException re)throw re;throw new SQLException(e);}finally{c.setAutoCommit(true);}}
    }

    private List<Map<String,Object>> holders(Connection c,String account)throws SQLException{List<Map<String,Object>> out=new ArrayList<>();try(PreparedStatement p=c.prepareStatement("SELECT u.user_id,u.full_name,u.email,h.holder_role,h.holder_status,h.joined_at FROM account_holders h JOIN users u ON u.user_id=h.user_id WHERE h.account_number=? ORDER BY h.holder_role")){p.setString(1,account);try(ResultSet r=p.executeQuery()){while(r.next()){Map<String,Object>m=new LinkedHashMap<>();m.put("userId",r.getInt(1));m.put("fullName",r.getString(2));m.put("email",r.getString(3));m.put("role",r.getString(4));m.put("status",r.getString(5));m.put("joinedAt",r.getTimestamp(6)==null?"":r.getTimestamp(6).toString());out.add(m);}}}return out;}
    private List<Map<String,Object>> invitations(int uid)throws SQLException{List<Map<String,Object>>o=new ArrayList<>();String s="SELECT r.request_id,r.account_number,r.operating_instruction,r.created_at,u.full_name,u.email FROM joint_account_requests r JOIN users u ON u.user_id=r.inviter_user_id WHERE r.invitee_user_id=? AND r.request_status='PENDING'";try(Connection c=DatabaseConnection.getConnection();PreparedStatement p=c.prepareStatement(s)){p.setInt(1,uid);try(ResultSet r=p.executeQuery()){while(r.next()){Map<String,Object>m=new LinkedHashMap<>();m.put("requestId",r.getLong(1));m.put("accountNumber",r.getString(2));m.put("operatingInstruction",r.getString(3));m.put("createdAt",r.getTimestamp(4).toString());m.put("inviterName",r.getString(5));m.put("inviterEmail",r.getString(6));o.add(m);}}}return o;}
    private List<Map<String,Object>> pendingApprovals(int uid)throws SQLException{List<Map<String,Object>>o=new ArrayList<>();String s="SELECT q.request_id,q.account_number,q.transaction_type,q.amount,q.description,q.created_at,u.full_name FROM joint_transaction_requests q JOIN users u ON u.user_id=q.initiator_user_id JOIN account_holders h ON h.account_number=q.account_number AND h.user_id=? AND h.holder_status='ACTIVE' WHERE q.request_status='PENDING' AND q.initiator_user_id<>?";try(Connection c=DatabaseConnection.getConnection();PreparedStatement p=c.prepareStatement(s)){p.setInt(1,uid);p.setInt(2,uid);try(ResultSet r=p.executeQuery()){while(r.next()){Map<String,Object>m=new LinkedHashMap<>();m.put("requestId",r.getString(1));m.put("accountNumber",r.getString(2));m.put("type",r.getString(3));m.put("amount",r.getBigDecimal(4));m.put("description",r.getString(5));m.put("createdAt",r.getTimestamp(6).toString());m.put("initiatorName",r.getString(7));o.add(m);}}}return o;}
    private List<Map<String,Object>> activity(int uid)throws SQLException{List<Map<String,Object>>o=new ArrayList<>();String s="SELECT l.account_number,l.action,l.details,l.created_at,u.full_name FROM joint_account_activity l JOIN users u ON u.user_id=l.actor_user_id JOIN account_holders h ON h.account_number=l.account_number AND h.user_id=? AND h.holder_status='ACTIVE' ORDER BY l.created_at DESC LIMIT 40";try(Connection c=DatabaseConnection.getConnection();PreparedStatement p=c.prepareStatement(s)){p.setInt(1,uid);try(ResultSet r=p.executeQuery()){while(r.next()){Map<String,Object>m=new LinkedHashMap<>();m.put("accountNumber",r.getString(1));m.put("action",r.getString(2));m.put("details",r.getString(3));m.put("createdAt",r.getTimestamp(4).toString());m.put("actor",r.getString(5));o.add(m);}}}return o;}
    private String activeMandate(Connection c,String account,int uid)throws SQLException{try(PreparedStatement p=c.prepareStatement("SELECT a.operating_instruction FROM accounts a JOIN account_holders h ON h.account_number=a.account_number WHERE a.account_number=? AND a.status='ACTIVE' AND h.user_id=? AND h.holder_status='ACTIVE' FOR UPDATE")){p.setString(1,account);p.setInt(2,uid);try(ResultSet r=p.executeQuery()){if(!r.next())throw new SecurityException("You are not an active holder of this account, or the account is not active.");return r.getString(1);}}}
    private void execute(Connection c,int actor,String account,String type,String recipient,double amount,String desc)throws SQLException{
        activeMandate(c,account,actor); String target=recipient;
        if(type.equals("TRANSFER")){if(account.compareTo(target)<0){lock(c,account);lock(c,target);}else{lock(c,target);lock(c,account);}}
        else lock(c,account);
        BigDecimal value=BigDecimal.valueOf(amount).setScale(2,RoundingMode.HALF_UP);
        BigDecimal balance;try(PreparedStatement p=c.prepareStatement("SELECT balance FROM accounts WHERE account_number=? AND status='ACTIVE' FOR UPDATE")){p.setString(1,account);try(ResultSet r=p.executeQuery()){if(!r.next())throw new IllegalStateException("Account is unavailable.");balance=r.getBigDecimal(1);}}
        if(type.equals("WITHDRAWAL")||type.equals("TRANSFER")){if(balance.compareTo(value)<0)throw new IllegalStateException("Insufficient funds.");updateBalance(c,account,balance.subtract(value));}
        else updateBalance(c,account,balance.add(value));
        if(type.equals("TRANSFER")){BigDecimal rb;try(PreparedStatement p=c.prepareStatement("SELECT balance FROM accounts WHERE account_number=? AND status='ACTIVE' FOR UPDATE")){p.setString(1,target);try(ResultSet r=p.executeQuery()){if(!r.next())throw new IllegalArgumentException("Recipient account is not active or does not exist.");rb=r.getBigDecimal(1);}}updateBalance(c,target,rb.add(value));insertTxn(c,"JTRF",account,"TRANSFER_DEBIT",amount,target,desc);insertTxn(c,"JTRF",target,"TRANSFER_CREDIT",amount,account,desc);}
        else insertTxn(c,type.equals("DEPOSIT")?"JDEP":"JWD",account,type.equals("DEPOSIT")?"DEPOSIT":"WITHDRAWAL",amount,null,desc);
    }
    private void lock(Connection c,String account)throws SQLException{try(PreparedStatement p=c.prepareStatement("SELECT account_number FROM accounts WHERE account_number=? FOR UPDATE")){p.setString(1,account);try(ResultSet r=p.executeQuery()){if(!r.next())throw new IllegalArgumentException("Account not found.");}}}
    private void updateBalance(Connection c,String a,BigDecimal b)throws SQLException{try(PreparedStatement p=c.prepareStatement("UPDATE accounts SET balance=? WHERE account_number=?")){p.setBigDecimal(1,b);p.setString(2,a);p.executeUpdate();}}
    private void insertTxn(Connection c,String prefix,String account,String type,double amount,String ref,String desc)throws SQLException{String id=prefix+"-"+UUID.randomUUID().toString().replace("-","").substring(0,18);try(PreparedStatement p=c.prepareStatement("INSERT INTO transactions(transaction_id,account_number,transaction_type,amount,status,reference_account,description) VALUES(?,?,?,?,'SUCCESS',?,?)")){p.setString(1,id);p.setString(2,account);p.setString(3,type);p.setBigDecimal(4,BigDecimal.valueOf(amount).setScale(2,RoundingMode.HALF_UP));p.setString(5,ref);p.setString(6,desc);p.executeUpdate();}}
    private void audit(Connection c,int actor,String account,String action,String details)throws SQLException{try(PreparedStatement p=c.prepareStatement("INSERT INTO joint_account_activity(account_number,actor_user_id,action,details) VALUES(?,?,?,?)")){p.setString(1,account);p.setInt(2,actor);p.setString(3,action);p.setString(4,details);p.executeUpdate();}}
    private void bindRequest(PreparedStatement p,String id,String a,int uid,String t,String rec,double amt,String desc)throws SQLException{p.setString(1,id);p.setString(2,a);p.setInt(3,uid);p.setString(4,t);p.setString(5,rec);p.setBigDecimal(6,BigDecimal.valueOf(amt).setScale(2,RoundingMode.HALF_UP));p.setString(7,desc);}
    private static String normalizeMandate(String m){String v=req(m,"Operating mandate").toUpperCase(Locale.ROOT);if(!v.equals("EITHER_OR_SURVIVOR")&&!v.equals("JOINTLY"))throw new IllegalArgumentException("Choose Either or Survivor or Jointly.");return v;}
    private static String req(String s,String label){if(s==null||s.isBlank())throw new IllegalArgumentException(label+" is required.");return s.trim();}
}
