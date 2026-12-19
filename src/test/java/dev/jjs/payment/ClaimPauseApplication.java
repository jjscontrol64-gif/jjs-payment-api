package dev.jjs.payment;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.ConfigurableTransactionManager;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;

// Only the crash-test child JVM loads this class. No failpoint in the deployed application.
public class ClaimPauseApplication {
    public static void main(String[] args) {
        SpringApplication.run(new Class<?>[]{PaymentApplication.class, ClaimPauseApplication.class}, args);
    }

    @Bean
    InitializingBean pauseAfterClaim(ConfigurableTransactionManager manager) {
        return () -> manager.addListener(new TransactionExecutionListener() {
            @Override
            public void afterCommit(TransactionExecution tx, Throwable failure) {
                String name = tx.getTransactionName();
                if (failure != null || name == null || !(name.endsWith(".claimConfirmation")
                        || name.endsWith(".claimCancellation"))) return;
                // JDBC commit has completed but the proxy has not returned the claim to PaymentService.
                System.out.println("PAUSED_AFTER_COMMIT " + name);
                try {
                    new CountDownLatch(1).await(40, TimeUnit.SECONDS);
                    throw new IllegalStateException("Test did not terminate the child JVM");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
        });
    }
}
