-- New object keys are "<32-hex-token>/<original filename>" so stored objects
-- keep the user's filename and extension. Legacy 32-character keys still fit.
ALTER TABLE file_assets ALTER COLUMN object_key TYPE VARCHAR(320);
