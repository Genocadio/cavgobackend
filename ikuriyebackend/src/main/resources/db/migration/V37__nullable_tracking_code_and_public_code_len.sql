-- V37: Allow packages to be created without a tracking_code (customer packages
-- start with NULL tracking_code and receive the NexID credential code on first
-- acceptance/bind; worker/driver packages bind a NexID credential at creation).
-- Also widen package_credential_stock.public_code to accommodate 7+ char NexID
-- quick codes (e.g. JTWPE0R).

ALTER TABLE packages
    ALTER COLUMN tracking_code DROP NOT NULL;

ALTER TABLE package_credential_stock
    ALTER COLUMN public_code TYPE VARCHAR(32);
