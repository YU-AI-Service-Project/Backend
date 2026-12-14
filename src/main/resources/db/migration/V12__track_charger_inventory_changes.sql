ALTER TABLE chargers
  ADD COLUMN inventory_changed_run_id BIGINT UNSIGNED NULL;

UPDATE chargers
SET inventory_changed_run_id = inventory_run_id
WHERE inventory_run_id IS NOT NULL;
