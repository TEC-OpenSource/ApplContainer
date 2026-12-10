CREATE TABLE sample_assets (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    asset_code VARCHAR(20) NOT NULL UNIQUE,
    title VARCHAR(100) NOT NULL,
    team_code VARCHAR(12),
    active BOOLEAN NOT NULL DEFAULT true,
    cost DECIMAL(12,2),
    inspected_on DATE,
    recorded_at TIMESTAMP
);
