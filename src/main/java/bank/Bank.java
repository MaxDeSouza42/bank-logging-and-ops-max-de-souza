package bank;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * Bank – Max De Souza
 * - Transaktions-Logging je Konto
 * - Validierung von Beträgen (positiv; Darstellung mit exakt 2 Dezimalen, ohne Aufrunden)
 * - deposit / withdraw / transfer inkl. Rollback und korrektem Logging
 * - Credit-Account Regeln: als Quelle blockiert; als Ziel nie > 0, Auto-Close via Hook bei 0
 *
 * Hinweise:
 * - Diese Klasse erwartet, dass es Account/Customer/PersonalAccount/CorporateAccount/CreditAccount gibt.
 * - Die Credit-spezifischen Lebenszyklus-Funktionen sind als Hooks vorgesehen (werden von Person A gefüllt).
 */
public class Bank {

    // ---------- Datenhaltung ----------
    private final Map<String, Customer> customers = new HashMap<>();
    private final Map<String, Account>  accounts  = new HashMap<>();
    private final Map<String, Set<String>> customerAccounts = new HashMap<>();

    // ---------- Max: Transaktions-Logs ----------
    private final Map<String, List<String>> txLogs = new HashMap<>();

    // ---------- Hoos für Dogan ----------
    // Ist dies ein Credit-Konto?
    protected boolean isCreditAccount(String accountId) { return false; }
    // Gibt die Basis-Konto-ID zu einem Credit-Konto zurück
    protected String getCreditBaseAccountId(String creditId) { return null; }
    // Wird aufgerufen, wenn ein Credit-Konto exakt 0 erreicht (Auto-Close).
    protected void autoCloseCreditIfZero(String creditId) { /* von Person A befüllen */ }
    // Ist dies die erste Operation auf dem Credit-Konto (für einmalige Auszahlung)?
    protected boolean isFirstCreditOperation(String creditId) { return false; }

    // ---------- Kunden ----------
    public String registerCustomer(String firstName, String lastName, Date birthDay) {
        Customer c = new Customer(firstName, lastName, birthDay);
        customers.put(c.getId(), c);
        customerAccounts.putIfAbsent(c.getId(), new HashSet<>());
        return c.getId();
    }

    public Collection<String> getCustomers(String firstName, String lastName, Date birthDay) {
        List<String> out = new ArrayList<>();
        for (Customer c : customers.values()) {
            if (Objects.equals(firstName, c.getFirstName())
                    && Objects.equals(lastName, c.getLastName())
                    && sameDay(birthDay, c.getBirthDay())) {
                out.add(c.getId());
            }
        }
        return out;
    }

    // ---------- Konten anlegen / entfernen (neutral) ----------
    public Optional<String> registerCorporateAccount(String... customerId) {
        if (customerId == null || customerId.length == 0) return Optional.empty();
        for (String id : customerId) if (!customers.containsKey(id)) return Optional.empty();

        Account acc = new CorporateAccount(customerId);
        accounts.put(acc.getId(), acc);
        txLogs.put(acc.getId(), new ArrayList<>());
        for (String id : customerId) {
            customerAccounts.computeIfAbsent(id, k -> new HashSet<>()).add(acc.getId());
        }
        return Optional.of(acc.getId());
    }

    public Optional<String> registerPersonalAccount(String customerId) {
        if (customerId == null || !customers.containsKey(customerId)) return Optional.empty();

        Account acc = new PersonalAccount(customerId);
        accounts.put(acc.getId(), acc);
        txLogs.put(acc.getId(), new ArrayList<>());
        customerAccounts.computeIfAbsent(customerId, k -> new HashSet<>()).add(acc.getId());
        return Optional.of(acc.getId());
    }

    public boolean removeAccount(String accountId) {
        Account removed = accounts.remove(accountId);
        if (removed == null) return false;
        for (Set<String> ids : customerAccounts.values()) ids.remove(accountId);
        txLogs.remove(accountId);
        return true;
    }

    // ---------- Abfragen ----------
    public Optional<BigDecimal> getBalance(String accountId) {
        Account acc = accounts.get(accountId);
        return acc == null ? Optional.empty() : Optional.of(acc.getBalance());
    }

    public Optional<Collection<String>> getAccounts(String customerId) {
        if (!customers.containsKey(customerId)) return Optional.empty();
        Set<String> ids = customerAccounts.getOrDefault(customerId, Collections.emptySet());
        return Optional.of(Collections.unmodifiableSet(ids));
    }

    public Optional<BigDecimal> getTotalBalance(String customerId) {
        if (!customers.containsKey(customerId)) return Optional.empty();
        BigDecimal sum = BigDecimal.ZERO;
        for (String id : customerAccounts.getOrDefault(customerId, Collections.emptySet())) {
            Account acc = accounts.get(id);
            if (acc != null) sum = sum.add(acc.getBalance());
        }
        return Optional.of(sum);
    }

    public Optional<List<String>> getTransactions(String accountId){
        if (!accounts.containsKey(accountId)) return Optional.empty();
        return Optional.of(Collections.unmodifiableList(txLogs.getOrDefault(accountId, Collections.emptyList())));
    }

    // ---------- Max: Operationen mit Logging ----------

    /** Deposit — loggt "Deposit:<positive_amount>:<status>" (nur bei gültigen Inputs). */
    public boolean deposit(String accountId, BigDecimal amount) {
        Account acc = accounts.get(accountId);
        if (acc == null || !isPositive(amount)) return false; // ungültig → kein Log

        boolean ok = acc.deposit(amount);
        addLog(accountId, "Deposit:" + fmtPos(amount) + ":" + ok);

        if (!ok) return false;

        // Credit als Ziel: nie > 0; bei 0 Auto-Close via Hook
        if (isCreditAccount(accountId)) {
            int cmp = acc.getBalance().compareTo(BigDecimal.ZERO);
            if (cmp > 0) {
                // Überzahlung -> zurückrollen + Log umdrehen
                acc.withdraw(amount);
                replaceLastLogAsFailed(accountId);
                return false;
            } else if (cmp == 0) {
                autoCloseCreditIfZero(accountId);
            }
        }
        return true;
    }

    /** Withdraw — loggt "Withdrawal:<negative_amount>:<status>" (nur bei gültigen Inputs). */
    public boolean withdraw(String accountId, BigDecimal amount) {
        Account acc = accounts.get(accountId);
        if (acc == null || !isPositive(amount)) return false;

        boolean ok;
        // Credit als Quelle immer verbieten (Auszahlungen nur via einmalige Transfer-Logik)
        if (isCreditAccount(accountId)) {
            ok = false;
        } else {
            ok = acc.withdraw(amount);
        }
        addLog(accountId, "Withdrawal:" + fmtNeg(amount) + ":" + ok);
        return ok;
    }

    /**
     * Transfer — Quelle immer loggen; Ziel nur bei Erfolg.
     * Quelle: "TransferTo:<destId>:<negative_amount>:<status>"
     * Ziel (nur bei Erfolg): "TransferFrom:<srcId>:<positive_amount>:true"
     */
    public boolean transfer(String fromAccountId, String toAccountId, BigDecimal amount) {
        if (Objects.equals(fromAccountId, toAccountId)) return false;
        if (!isPositive(amount)) return false;

        Account from = accounts.get(fromAccountId);
        Account to   = accounts.get(toAccountId);
        if (from == null || to == null) return false;

        // Credit als Quelle: nur 1×, nur an Base (wird über Hooks geprüft)
        boolean allowed = true;
        if (isCreditAccount(fromAccountId)) {
            String base = getCreditBaseAccountId(fromAccountId);
            allowed = isFirstCreditOperation(fromAccountId) && Objects.equals(base, toAccountId);
        }

        boolean ok = false;

        if (allowed) {
            if (isCreditAccount(toAccountId)) {
                // Überzahlung verhindern: neuer Saldo darf nie > 0 werden
                BigDecimal newBal = to.getBalance().add(amount);
                if (newBal.compareTo(BigDecimal.ZERO) <= 0 && from.withdraw(amount)) {
                    // Direkt buchen (kein extra Deposit-Log auf Ziel)
                    to.balance = newBal;
                    ok = true;
                    if (newBal.compareTo(BigDecimal.ZERO) == 0) {
                        addLog(fromAccountId, "TransferTo:" + toAccountId + ":" + fmtNeg(amount) + ":true");
                        addLog(toAccountId, "TransferFrom:" + fromAccountId + ":" + fmtPos(amount) + ":true");
                        autoCloseCreditIfZero(toAccountId);
                        return true;
                    }
                }
            } else {
                // normaler Transfer
                if (from.withdraw(amount)) {
                    to.balance = to.getBalance().add(amount); // direkt buchen
                    ok = true;
                }
            }
        }

        // Quelle immer (bei gültigen Inputs) loggen
        addLog(fromAccountId, "TransferTo:" + toAccountId + ":" + fmtNeg(amount) + ":" + ok);

        // Ziel nur bei Erfolg
        if (ok) {
            addLog(toAccountId, "TransferFrom:" + fromAccountId + ":" + fmtPos(amount) + ":true");
        }
        return ok;
    }

    // ---------- Helfer (Max) ----------

    private boolean isPositive(BigDecimal a) {
        return a != null && a.signum() > 0;
    }

    // exakt 2 Dezimalen; ohne Aufrunden (abschneiden, falls nötig)
    private String toScale2(BigDecimal a) {
        try {
            return a.setScale(2, RoundingMode.UNNECESSARY).toPlainString();
        } catch (ArithmeticException ex) {
            return a.setScale(2, RoundingMode.DOWN).toPlainString();
        }
    }
    private String fmtPos(BigDecimal a) { return toScale2(a.abs()); }
    private String fmtNeg(BigDecimal a) { return toScale2(a.abs().negate()); }

    private void addLog(String accountId, String entry) {
        txLogs.computeIfAbsent(accountId, k -> new ArrayList<>()).add(entry);
    }

    private void replaceLastLogAsFailed(String accountId) {
        List<String> l = txLogs.get(accountId);
        if (l == null || l.isEmpty()) return;
        int i = l.size() - 1;
        String last = l.get(i);
        if (last.endsWith(":true")) {
            l.set(i, last.substring(0, last.length() - 4) + "false");
        }
    }

    private boolean sameDay(Date a, Date b) {
        if (a == null || b == null) return Objects.equals(a, b);
        Calendar ca = Calendar.getInstance();
        ca.setTime(a);
        Calendar cb = Calendar.getInstance();
        cb.setTime(b);
        return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR)
                && ca.get(Calendar.MONTH) == cb.get(Calendar.MONTH)
                && ca.get(Calendar.DAY_OF_MONTH) == cb.get(Calendar.DAY_OF_MONTH);
    }
}
