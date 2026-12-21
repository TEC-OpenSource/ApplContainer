CREATE TABLE test_excel (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    row_code VARCHAR(20) NOT NULL UNIQUE,
    text_value VARCHAR(100) NOT NULL,
    bool_value BOOLEAN NOT NULL DEFAULT true,
    num_value DECIMAL(12,2),
    date_value DATE,
    timestamp_value TIMESTAMP
);
