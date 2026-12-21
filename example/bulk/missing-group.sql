SELECT r.row_code, r.text_value
FROM test_rows AS r
LEFT JOIN test_groups AS g ON r.group_code = g.group_code
WHERE g.group_code IS NULL
ORDER BY r.row_code;
