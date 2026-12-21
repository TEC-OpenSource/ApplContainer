SELECT child.group_label, parent.group_label AS parent_name
FROM fixture_join_groups AS child
INNER JOIN fixture_join_groups AS parent ON child.parent_code = parent.group_code
WHERE parent.group_code = 'G01'
ORDER BY child.group_code;
