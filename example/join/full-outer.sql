SELECT a.row_code, t.group_label
FROM fixture_join_rows AS a
FULL OUTER JOIN fixture_join_groups AS t ON a.group_code = t.group_code
ORDER BY a.row_code, t.group_code;
