SELECT child.group_label, parent.group_label AS parent_label
FROM test_groups AS child
INNER JOIN test_groups AS parent ON child.parent_code = parent.group_code
WHERE parent.group_code = 'G01'
ORDER BY child.group_code;
