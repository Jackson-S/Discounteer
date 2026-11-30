-- Email content (bodies + List-Unsubscribe) is now stored encrypted in content_enc.
-- Existing plaintext rows are encrypted by the application on its next start (it holds the key), after
-- which html_body, text_body and list_unsubscribe stay NULL.
ALTER TABLE emails ADD COLUMN content_enc BYTEA;
