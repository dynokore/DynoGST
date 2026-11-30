-- INV-T-31020; INV-REQ-1101 behaviour 24 (c): the recorded facts of a signing key's life. A fact is written once and
-- never changed (insert-only): FIRST_CURRENT is the time a key was first seen in a current slot; RETIRED is the time
-- the key was found in neither slot of its use after a newer key became current. The key rows themselves
-- (access.verification_key, access.link_session_key) are never changed. Platform data: the rows carry the reserved
-- platform tenant and are read under that binding, like access.link_session_key.

CREATE TABLE access.signing_key_fact (
    id          uuid        PRIMARY KEY,
    tenant_id   uuid        NOT NULL,
    kid         text        NOT NULL CHECK (length(kid) BETWEEN 1 AND 32),
    fact        text        NOT NULL CHECK (fact IN ('FIRST_CURRENT', 'RETIRED')),
    fact_at     timestamptz NOT NULL,
    UNIQUE (tenant_id, kid, fact)
);

ALTER TABLE access.signing_key_fact ENABLE ROW LEVEL SECURITY;
ALTER TABLE access.signing_key_fact FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON access.signing_key_fact
    USING      (tenant_id = (select access.bound_tenant()))
    WITH CHECK (tenant_id = (select access.bound_tenant()));

GRANT SELECT, INSERT ON access.signing_key_fact TO access_runtime;
