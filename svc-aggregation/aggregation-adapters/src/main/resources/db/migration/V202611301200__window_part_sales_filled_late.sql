SET lock_timeout = '5s';
-- V202611301200 (INV-T-29882; INV-REQ-439, INV-AC-29881): a closed window part records that late sales filled its
-- sales aggregate, which held no line. Such a part keeps the credit-note-side rules for its late refunds. Only the
-- fill writes the column. No backfill: before this release nothing gave the sales aggregate of a closed part its
-- first line.
alter table aggregation.aggregate_window_part
    add column sales_filled_late boolean not null default false;
grant update (sales_filled_late) on aggregation.aggregate_window_part to aggregation_runtime;
