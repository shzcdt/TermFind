CREATE TABLE IF NOT EXISTS books (
    id           BIGSERIAL PRIMARY KEY,
    title        VARCHAR(255) NOT NULL,
    pdf_path     VARCHAR(1024),
    total_pages  INTEGER,
    file_hash    VARCHAR(64) UNIQUE,       -- SHA-256 содержимого (дедуп загрузок)
    author       VARCHAR(255),
    year         INTEGER,
    toc          JSONB,                    -- оглавление из закладок PDF (Фаза B)
    uploaded_by  BIGINT                    -- telegram_id загрузившего
);

CREATE TABLE IF NOT EXISTS terms (
    id               BIGSERIAL PRIMARY KEY,
    display_form     VARCHAR(255) NOT NULL,
    normalized_form  VARCHAR(255) NOT NULL UNIQUE,
    finalized        BOOLEAN NOT NULL DEFAULT FALSE,  -- модерация админом завершена
    summary          TEXT,                            -- кэш нейро-объяснения
    is_verified      BOOLEAN NOT NULL DEFAULT FALSE,  -- крауд-верификация (Фаза D)
    upvotes          INTEGER NOT NULL DEFAULT 0,
    downvotes        INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS entries (
    id           BIGSERIAL PRIMARY KEY,
    term_id      BIGINT NOT NULL REFERENCES terms (id),
    book_id      BIGINT NOT NULL REFERENCES books (id),
    page_number  INTEGER NOT NULL,
    text         VARCHAR(4000) NOT NULL,
    entry_type   VARCHAR(16) NOT NULL CHECK (entry_type IN ('DEFINITION', 'MENTION')),
    approved     BOOLEAN NOT NULL DEFAULT FALSE,
    llm_type     VARCHAR(16),             -- DEFINITION | USAGE | NOISE (Фаза C)
    llm_score    DOUBLE PRECISION
);

CREATE TABLE IF NOT EXISTS users (
    id           BIGSERIAL PRIMARY KEY,
    telegram_id  BIGINT NOT NULL UNIQUE,
    created_at   TIMESTAMP NOT NULL
);

CREATE TABLE IF NOT EXISTS subjects (
    id           BIGSERIAL PRIMARY KEY,
    name         VARCHAR(255) NOT NULL UNIQUE,
    description  TEXT,
    approved     BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE TABLE IF NOT EXISTS book_subjects (
    book_id      BIGINT NOT NULL REFERENCES books (id),
    subject_id   BIGINT NOT NULL REFERENCES subjects (id),
    PRIMARY KEY (book_id, subject_id)
);

CREATE INDEX IF NOT EXISTS idx_entries_term ON entries (term_id);
CREATE INDEX IF NOT EXISTS idx_entries_book_page ON entries (book_id, page_number);

CREATE TABLE pages (
    id BIGSERIAL PRIMARY KEY,
    book_id BIGINT NOT NULL REFERENCES books (id),
    page_number INTEGER NOT NULL,
    cleaned_text TEXT NOT NULL,
    CONSTRAINT uq_pages_book_page UNIQUE (book_id, page_number)
);

CREATE TABLE book_requests (
    id BIGSERIAL PRIMARY KEY,
    user_telegram_id BIGINT NOT NULL,
    subject_id BIGINT NOT NULL REFERENCES subjects (id),
    file_hash VARCHAR(255) NOT NULL,
    pdf_path VARCHAR(255) NOT NULL,
    title VARCHAR(255),
    author VARCHAR(255),
    status VARCHAR(255) NOT NULL CHECK (status IN ('PENDING','APPROVED','REJECTED')),
    admin_comment VARCHAR(255),
    created_at TIMESTAMP NOT NULL
);

CREATE TABLE feedback (
    id BIGSERIAL PRIMARY KEY,
    user_telegram_id BIGINT NOT NULL,
    term_id BIGINT NOT NULL REFERENCES terms (id),
    is_helpful BOOLEAN NOT NULL,
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_feedback_user_term UNIQUE (user_telegram_id, term_id)
);

CREATE TABLE answer_feedback (
    id BIGSERIAL PRIMARY KEY,
    user_telegram_id BIGINT NOT NULL,
    term_id BIGINT NOT NULL REFERENCES terms (id),
    kind VARCHAR(255) NOT NULL CHECK (kind IN ('EXPLAIN','SIMPLER','STRICTER')),
    is_helpful BOOLEAN NOT NULL,
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_answer_feedback UNIQUE (user_telegram_id, term_id, kind)
);

CREATE TABLE images (
    id BIGSERIAL PRIMARY KEY,
    book_id BIGINT NOT NULL REFERENCES books (id),
    page_number INTEGER NOT NULL,
    image_path VARCHAR(255) NOT NULL,
    source VARCHAR(255) NOT NULL,
    description TEXT,
    CONSTRAINT uq_images_book_page UNIQUE (book_id, page_number)
);

CREATE TABLE llm_cache (
    key VARCHAR(64) PRIMARY KEY,
    value TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL,
    expires_at TIMESTAMP NOT NULL
);
