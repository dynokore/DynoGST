-- V202612011000__create_orphan_alert_version.sql (INV-T-26786; INV-REQ-895 ACC-001; CS-19)
-- Run only by the service's migration Job as access_migrate (never at start-up).
-- The stateVersion counter of AccessAlertStateSettled per entity and ACC code. It survives a close, which is why it is
-- not access.orphan_alert_state (that row is deleted when the condition ends); the runtime role cannot delete it.
SET lock_timeout = '5s';

CREATE TABLE access.orphan_alert_version (
    tenant_id     uuid   NOT NULL,
    entity_ref    text   NOT NULL CHECK (length(entity_ref) BETWEEN 1 AND 128 AND entity_ref ~ '[^[:space:]]'),
    acc_code      text   NOT NULL CHECK (acc_code = 'ACC-001'),
    state_version bigint NOT NULL CHECK (state_version >= 1),
    PRIMARY KEY (tenant_id, entity_ref, acc_code)
);

ALTER TABLE access.orphan_alert_version ENABLE ROW LEVEL SECURITY;
ALTER TABLE access.orphan_alert_version FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON access.orphan_alert_version
    USING      (tenant_id = (select access.bound_tenant()))
    WITH CHECK (tenant_id = (select access.bound_tenant()));

GRANT SELECT, INSERT, UPDATE ON access.orphan_alert_version TO access_runtime;
