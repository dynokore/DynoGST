-- V202611251000__mapping_pack_client_note.sql (INV-T-28439; INV-REQ-997, owner UI-4 A).
-- The optional plain-language note the submitting agent writes for the client signatory, fixed with the pack version.
-- A column of rules.pack_registry: no trigger guards the registry row against an update after SUBMITTED (V1 freezes it
-- from ARMED on and V202611091020 limits the status moves only), and the row's tenant policies of V1 already isolate it.
-- The note is written only by the statement that moves the pack from DRAFT to SUBMITTED. Run as rules_migrate.
--
-- The checks are those of the use case, written as explicit code points so they do not depend on the database locale:
-- no ISO control character (U+0001 to U+001F, U+007F to U+009F; text cannot hold U+0000), not blank (the remaining
-- whitespace of Kotlin's isBlank: the Unicode space, line and paragraph separators, the non-breaking ones included)
-- and at most 1000 code points (char_length counts code points in a UTF8 database). The empty string is blank.
alter table rules.pack_registry add column client_note text null;
alter table rules.pack_registry add constraint pack_registry_client_note_text
    check (client_note is null
        or (char_length(client_note) <= 1000
            and client_note !~ '[\u0001-\u001F\u007F-\u009F]'
            and client_note !~ '^[\u0020\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000]*$'));
