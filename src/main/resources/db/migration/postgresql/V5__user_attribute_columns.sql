CREATE TABLE "${users}".user_attribute_columns (
    position integer PRIMARY KEY,
    attribute_key text NOT NULL UNIQUE CHECK (length(attribute_key) BETWEEN 1 AND 128)
);
INSERT INTO "${users}".user_attribute_columns VALUES (1,'사번'),(2,'이름'),(3,'팀');
INSERT INTO "${users}".user_attribute_columns
SELECT 3 + row_number() OVER (ORDER BY attribute_key), attribute_key
FROM (SELECT DISTINCT attribute_key FROM "${users}".user_attributes
      WHERE attribute_key NOT IN ('사번','이름','팀')) existing;

GRANT SELECT, INSERT, DELETE ON "${users}".user_attribute_columns TO app_meta_user;
