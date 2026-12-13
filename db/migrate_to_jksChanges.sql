-- -----------------------------------------------------------------------------
-- Migration script to prepare the database for the JCEKS Keystore (nithin/jksChanges)
-- -----------------------------------------------------------------------------

-- The jksChanges branch introduces the ability to store key material exclusively 
-- in the JCEKS keystore file, meaning the database no longer requires raw key material.
-- Therefore, the key_value column must be made nullable.

ALTER TABLE key_management ALTER COLUMN key_value DROP NOT NULL;
