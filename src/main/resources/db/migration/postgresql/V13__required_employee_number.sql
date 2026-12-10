INSERT INTO "${users}".user_attribute_columns (position, attribute_key)
SELECT COALESCE(MAX(position), 0) + 1, '사번'
FROM "${users}".user_attribute_columns
HAVING COUNT(CASE WHEN attribute_key = '사번' THEN 1 END) = 0;
