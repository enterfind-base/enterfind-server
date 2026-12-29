package enterfind.server.dao;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import enterfind.server.model.DatabaseExtension;
import enterfind.server.model.DatabaseExtension.Status;
import enterfind.server.model.DatabaseInfo;

@SpringBootTest
class DatabaseInfoDaoTest {

    @Autowired
    private DatabaseInfoDao dao;
    @Autowired
    private DBAccess dbAccess;

    @Test
    void reportsVersionAndRequiredExtension() {
        DatabaseInfo info = dao.getDatabaseInfo();

        assertThat(info.version()).matches("\\d+.*");
        DatabaseExtension trgm = info.extensions().getFirst();
        assertThat(trgm.name()).isEqualTo("pg_trgm");
        assertThat(trgm.required()).isTrue();
        assertThat(trgm.status()).isEqualTo(Status.ENABLED);
        assertThat(trgm.version()).isNotBlank();
    }

    @Test
    void tellsAvailableFromNotInstalled() {
        String notEnabled = dbAccess.queryForList("""
            SELECT name FROM pg_available_extensions
            WHERE installed_version IS NULL ORDER BY name LIMIT 1""", String.class).getFirst();

        DatabaseExtension available = dao.findExtension(notEnabled, "test", false);
        assertThat(available.status()).isEqualTo(Status.AVAILABLE);
        assertThat(available.version()).isNull();
        assertThat(dao.findExtension("no_such_extension", "test", false).status()).isEqualTo(Status.NOT_INSTALLED);
    }
}
