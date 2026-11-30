-- V202611300900__one_pending_identity_triple_change.sql (INV-T-30133, INV-AC-30694; CS-19)
-- At most one PENDING_CONFIRMATION identity triple change per (tenant_id, entity_ref, constitution, effective_from):
-- two proposals that overlapped could both stay pending. The partial unique index holds the rule for every writer. The
-- repair first keeps the latest pending row of each such key (created_at, then id) and supersedes the others; no row is
-- deleted. The migration login owns the table and forced row-level security binds the owner, so with no bound tenant the
-- repair would see no row. FORCE is therefore lifted for the repair only and restored in the same transaction, under the
-- table lock the first ALTER TABLE takes. Row-level security stays enabled, so no other role is exempt at any point.

SET lock_timeout = '5s';

ALTER TABLE masterdata.identity_triple_change NO FORCE ROW LEVEL SECURITY;

UPDATE masterdata.identity_triple_change AS change
   SET state = 'SUPERSEDED',
       updated_at = now(),
       version = change.version + 1
  FROM (SELECT id,
               row_number() OVER (
                   PARTITION BY tenant_id, entity_ref, constitution, effective_from
                   ORDER BY created_at DESC, id DESC
               ) AS position
          FROM masterdata.identity_triple_change
         WHERE state = 'PENDING_CONFIRMATION') AS pending
 WHERE change.id = pending.id
   AND pending.position > 1;

ALTER TABLE masterdata.identity_triple_change FORCE ROW LEVEL SECURITY;

CREATE UNIQUE INDEX identity_triple_change_one_pending
    ON masterdata.identity_triple_change (tenant_id, entity_ref, constitution, effective_from)
    WHERE state = 'PENDING_CONFIRMATION';
