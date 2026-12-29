package enterfind.server.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import enterfind.server.controller.DatabaseController;
import enterfind.server.dao.DBAccess;
import enterfind.server.dao.Schema;
import enterfind.server.exception.InvalidArgumentException;
import enterfind.server.exception.SystemIssueException;
import enterfind.server.model.DatabaseMaintenance;
import enterfind.server.model.DatabaseMaintenance.Status;
import enterfind.server.model.UserLevel;
import enterfind.server.security.AuthContext;

class DatabaseMaintenanceServiceTest {

    private final DBAccess dbAccess = mock(DBAccess.class);
    private final Schema schema = mock(Schema.class);
    private final DatabaseMaintenanceService service = new DatabaseMaintenanceService(dbAccess, schema);

    @Test
    void aSecondStartJoinsTheRunInProgress() throws Exception {
        CountDownLatch vacuum = new CountDownLatch(1);
        when(dbAccess.executeAdmin("VACUUM ANALYZE")).thenAnswer(call -> vacuum.await(10, TimeUnit.SECONDS) ? 0 : 1);
        assertThat(service.latest().status()).isEqualTo(Status.NOT_RUN);

        DatabaseMaintenance first = service.start();
        assertThat(first.status()).isEqualTo(Status.RUNNING);
        assertThat(first.durationSeconds()).isNull();
        assertThat(service.start()).isEqualTo(first);
        service.runAndWait(); // the schedule: returns at once
        assertThat(service.latest()).isEqualTo(first);

        vacuum.countDown();
        DatabaseMaintenance finished = waitUntilOver();
        assertThat(finished.status()).isEqualTo(Status.FINISHED);
        assertThat(finished.dateStarted()).isEqualTo(first.dateStarted());
        assertThat(finished.durationSeconds()).isNotNull();
        verify(dbAccess, times(1)).executeAdmin("VACUUM ANALYZE");
    }

    @Test
    void aFailureIsReportedAndCanBeRetried() throws Exception {
        when(dbAccess.executeAdmin("VACUUM ANALYZE"))
                .thenThrow(new SystemIssueException("Admin SQL execution failed", new RuntimeException("disk full")))
                .thenReturn(0);

        service.start();
        DatabaseMaintenance failed = waitUntilOver();
        assertThat(failed.status()).isEqualTo(Status.FAILED);
        assertThat(failed.error()).isEqualTo("disk full");

        service.runAndWait();
        assertThat(service.latest().status()).isEqualTo(Status.FINISHED);
        assertThat(service.latest().error()).isNull();
    }

    @Test
    void isRefusedDuringASchemaUpdate() {
        when(schema.isSchemaUpdateInProgress()).thenReturn(true);

        assertThatThrownBy(service::start).isInstanceOf(InvalidArgumentException.class);
        assertThat(service.latest().status()).isEqualTo(Status.NOT_RUN);
        verify(dbAccess, never()).executeAdmin(anyString());
    }

    @Test
    void onlyAdministratorsSeeTheError() {
        AuthContext auth = mock(AuthContext.class);
        when(auth.hasPermission("admin", UserLevel.ADMIN)).thenReturn(true);
        DatabaseController controller = new DatabaseController(null, service, auth);
        DatabaseMaintenance failed = new DatabaseMaintenance(Status.FAILED, null, 1.0, "disk full");

        assertThat(controller.maintenanceError(failed, "admin")).isEqualTo("disk full");
        assertThat(controller.maintenanceError(failed, null)).isNull();
    }

    private DatabaseMaintenance waitUntilOver() throws InterruptedException {
        for (int i = 0; i < 500 && service.latest().status() == Status.RUNNING; i++) {
            Thread.sleep(10);
        }
        return service.latest();
    }
}
