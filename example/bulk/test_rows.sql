CREATE TABLE test_rows (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    row_code VARCHAR(20) NOT NULL UNIQUE,
    text_value VARCHAR(100) NOT NULL,
    group_code VARCHAR(12),
    bool_value BOOLEAN NOT NULL DEFAULT true,
    num_value DECIMAL(12,2),
    date_value DATE,
    timestamp_value TIMESTAMP
);
