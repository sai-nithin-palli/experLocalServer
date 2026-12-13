# FRDAC Local Server (Spring Boot 3.3.x, Java 21, PostgreSQL)

This is a **Maven** Spring Boot project that includes:
- JPA entities for all 18 tables
- Explicit integer-valued enums + JPA AttributeConverters (no ordinals)
- Base audit entity with JPA auditing (createdAt/createdBy/updatedAt/updatedBy)
- Flyway migration `V1__init_schema.sql`

> **Builder note:** Entities extend an abstract `BaseEntity`. To avoid Lombok `builder()` method conflicts during inheritance,
> this project uses Lombok `@SuperBuilder` on `BaseEntity` and all entities.

## Run
```bash
mvn clean install -DskipTests
mvn spring-boot:run
```

## Database
Configure via env vars or edit `application.yml`:
- `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD`

Flyway will run automatically on startup.
