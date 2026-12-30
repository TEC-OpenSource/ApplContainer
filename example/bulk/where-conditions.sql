SELECT row_code, text_value, group_code, date_value
FROM test_rows
WHERE (group_code IN ('G01', 'G02') OR row_code = 'R0003')
  AND row_code BETWEEN 'R0001' AND 'R0005'
  AND row_code NOT IN ('R0002', 'R0005')
  AND text_value NOT LIKE 'ABC-%'
ORDER BY row_code;
