ALTER TABLE entries ALTER COLUMN llm_score TYPE DOUBLE PRECISION;
ALTER TABLE book_requests ALTER COLUMN pdf_path TYPE VARCHAR(1024);
ALTER TABLE books ALTER COLUMN pdf_path TYPE VARCHAR(1024);
DROP INDEX IF EXISTS idx_terms_normalized;
CREATE INDEX IF NOT EXISTS idx_entries_term ON entries (term_id);
CREATE INDEX IF NOT EXISTS idx_entries_book_page ON entries (book_id, page_number);
CREATE INDEX idx_feedback_term_helpful ON feedback (term_id, is_helpful);

-- Preserve the oldest row among equally useful duplicates; prefer approved and classified data.
WITH duplicates AS (
    SELECT id, row_number() OVER (
        PARTITION BY term_id, book_id, page_number, entry_type, text
        ORDER BY approved DESC, (llm_type IS NOT NULL) DESC, id
    ) AS position
    FROM entries
)
DELETE FROM entries WHERE id IN (SELECT id FROM duplicates WHERE position > 1);
CREATE UNIQUE INDEX uq_entries_occurrence ON entries
    (term_id, book_id, page_number, entry_type, md5(text));

-- Legacy concurrent uploads can leave multiple pending requests for one file.
WITH duplicates AS (
    SELECT id, row_number() OVER (PARTITION BY file_hash ORDER BY id) AS position
    FROM book_requests WHERE status = 'PENDING'
)
UPDATE book_requests SET status = 'REJECTED', admin_comment = 'Duplicate pending upload'
WHERE id IN (SELECT id FROM duplicates WHERE position > 1);
CREATE UNIQUE INDEX uq_requests_pending_hash ON book_requests (file_hash) WHERE status = 'PENDING';
CREATE INDEX idx_requests_pending ON book_requests (id) WHERE status = 'PENDING';

ALTER TABLE pages ADD CONSTRAINT ck_page_number CHECK (page_number > 0);
ALTER TABLE entries ADD CONSTRAINT ck_entry_page_number CHECK (page_number > 0);
ALTER TABLE pages ADD COLUMN search_vector TSVECTOR GENERATED ALWAYS AS
    (to_tsvector('pg_catalog.russian', cleaned_text)) STORED;
CREATE INDEX idx_pages_search_vector ON pages USING GIN (search_vector);

CREATE TABLE corpus_revision (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    documents BIGINT NOT NULL DEFAULT 0,
    presentation BIGINT NOT NULL DEFAULT 0
);
INSERT INTO corpus_revision DEFAULT VALUES;
ALTER TABLE terms ADD COLUMN indexed_revision BIGINT NOT NULL DEFAULT -1;

CREATE TABLE indexing_jobs (
    id BIGSERIAL PRIMARY KEY,
    book_id BIGINT NOT NULL UNIQUE REFERENCES books (id),
    status VARCHAR(16) NOT NULL CHECK (status IN ('PENDING','RUNNING','COMPLETED','FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 3),
    available_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    lease_until TIMESTAMPTZ,
    token UUID,
    error VARCHAR(255),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((status = 'RUNNING') = (lease_until IS NOT NULL AND token IS NOT NULL))
);
CREATE INDEX idx_jobs_pending ON indexing_jobs (available_at, id) WHERE status = 'PENDING';
CREATE INDEX idx_jobs_running ON indexing_jobs (lease_until, id) WHERE status = 'RUNNING';

INSERT INTO indexing_jobs (book_id, status)
SELECT b.id, 'PENDING' FROM books b
WHERE b.pdf_path IS NOT NULL AND NOT EXISTS (SELECT FROM pages p WHERE p.book_id = b.id);

CREATE INDEX idx_llm_cache_expires ON llm_cache (expires_at);
INSERT INTO subjects (name, approved) VALUES
    ('Механика', TRUE), ('Термодинамика', TRUE), ('Электродинамика', TRUE), ('Оптика', TRUE),
    ('Квантовая механика', TRUE), ('Физика твёрдого тела', TRUE),
    ('Математическая физика', TRUE), ('Теория поля', TRUE)
ON CONFLICT (name) DO NOTHING;
