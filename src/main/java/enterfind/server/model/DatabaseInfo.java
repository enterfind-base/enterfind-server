package enterfind.server.model;

import java.util.List;

/** The PostgreSQL server Enterfind runs on. */
public record DatabaseInfo(String version, List<DatabaseExtension> extensions) {
}
