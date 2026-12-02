-- INV-T-31675 (INV-Q-29838 option A, storage part): the end-user token of a console session, kept server side and
-- sealed at rest (NIST SP 800-53 SC-28; AES-256-GCM, NIST SP 800-38D; OWASP ASVS V6.2). The column holds nonce,
-- ciphertext and tag together. There is no length check on it: the cap is the EndUserTokenSealer parameter
-- maxCiphertextBytes, which a constraint cannot make configurable. The five columns are all null or all set, so a
-- ciphertext never lives without the key id, tenant, subject and expiry that bind its associated data and lifetime.
-- Rows that exist before this migration keep all five null. The operator columns are not touched.
alter table console_bff.console_session
    add column end_user_token_ciphertext  bytea,
    add column end_user_token_key_id      text,
    add column end_user_token_tenant_id   uuid,
    add column end_user_token_subject     text,
    add column end_user_token_expires_at  timestamptz,
    add constraint console_session_end_user_token_all_or_none_ck
        check (
            (end_user_token_ciphertext is null) = (end_user_token_key_id is null)
            and (end_user_token_ciphertext is null) = (end_user_token_tenant_id is null)
            and (end_user_token_ciphertext is null) = (end_user_token_subject is null)
            and (end_user_token_ciphertext is null) = (end_user_token_expires_at is null)
        );

comment on column console_bff.console_session.end_user_token_ciphertext is
    'end-user token sealed with AES-256-GCM (12-byte nonce, ciphertext, tag), server-side only, never logged or returned';
