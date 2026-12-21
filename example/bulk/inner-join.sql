SELECT r.row_code, r.text_value, g.group_label
FROM test_rows AS r
INNER JOIN test_groups AS g ON r.group_code = g.group_code
ORDER BY r.row_code
LIMIT 10;
