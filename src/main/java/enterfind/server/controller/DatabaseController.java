package enterfind.server.controller;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.SchemaMapping;
import org.springframework.stereotype.Controller;

import enterfind.server.dao.DatabaseInfoDao;
import enterfind.server.model.DatabaseInfo;
import enterfind.server.model.DatabaseMaintenance;
import enterfind.server.model.UserLevel;
import enterfind.server.security.AuthContext;
import enterfind.server.service.DatabaseMaintenanceService;

/** The PostgreSQL server: what it is, and its maintenance. */
@Controller
public class DatabaseController {

    private final DatabaseInfoDao databaseInfoDao;
    private final DatabaseMaintenanceService databaseMaintenanceService;
    private final AuthContext authContext;

    public DatabaseController(DatabaseInfoDao databaseInfoDao, DatabaseMaintenanceService databaseMaintenanceService,
            AuthContext authContext) {
        this.databaseInfoDao = databaseInfoDao;
        this.databaseMaintenanceService = databaseMaintenanceService;
        this.authContext = authContext;
    }

    /** Resolved only when asked for, because every page asks for {@code about}. Needs no login, like the rest of it. */
    @SchemaMapping(typeName = "About", field = "database")
    public DatabaseInfo database() {
        return databaseInfoDao.getDatabaseInfo();
    }

    @SchemaMapping(typeName = "DatabaseInfo", field = "maintenance")
    public DatabaseMaintenance maintenance() {
        return databaseMaintenanceService.latest();
    }

    @SchemaMapping(typeName = "DatabaseMaintenance", field = "error")
    public String maintenanceError(DatabaseMaintenance maintenance, @Argument String token) {
        return authContext.hasPermission(token, UserLevel.ADMIN) ? maintenance.error() : null;
    }

    @MutationMapping
    public DatabaseMaintenance runDatabaseMaintenance(@Argument String token) {
        authContext.requireMutationAdmin(token);
        return databaseMaintenanceService.start();
    }
}
