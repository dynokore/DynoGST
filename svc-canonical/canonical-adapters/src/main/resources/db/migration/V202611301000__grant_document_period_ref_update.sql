-- V202611301000__grant_document_period_ref_update.sql (INV-T-30956; INV-REQ-582 behaviour 2).
-- A new version can move a document to another prescribed period. Least privilege (the pattern of V3__document.sql):
-- the runtime login gets update of this one column more; V3 grants update of prescribed_period_id already.
grant update (prescribed_period_ref) on canonical.document to canonical_runtime;
