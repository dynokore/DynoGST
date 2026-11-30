-- roles.sql (CS-19, S2-05): the role family a service's provisioning gives it (INV-REQ-1189 b2). It creates roles and
-- grants to them only (gst.jooq-codegen initScripts, INV-Q-4457); the integration tests run it first, then
-- schema.sql, as Testcontainers' superuser init scripts.
--   control_plane_migrate  the migration login: owns the schema and every table
--   control_plane_sys      NOLOGIN, owns the definer functions, granted to control_plane_migrate only
--   control_plane_runtime  the one runtime login: owns nothing, a member of no role
CREATE ROLE control_plane_migrate LOGIN PASSWORD 'control_plane_migrate_pw' NOSUPERUSER NOBYPASSRLS NOCREATEROLE;
CREATE ROLE control_plane_sys NOLOGIN NOSUPERUSER NOBYPASSRLS NOCREATEROLE;
GRANT control_plane_sys TO control_plane_migrate;
CREATE ROLE control_plane_runtime LOGIN PASSWORD 'control_plane_runtime_pw' NOSUPERUSER NOBYPASSRLS;
