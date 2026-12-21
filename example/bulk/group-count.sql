SELECT g.group_code, g.group_label, COUNT(r.row_code) AS row_count
FROM test_groups AS g
LEFT JOIN test_rows AS r ON g.group_code = r.group_code
GROUP BY g.group_code, g.group_label
ORDER BY g.group_code;
