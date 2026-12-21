SELECT a.row_code, t.group_code
FROM fixture_join_rows AS a
CROSS JOIN fixture_join_groups AS t
ORDER BY a.row_code, t.group_code;
