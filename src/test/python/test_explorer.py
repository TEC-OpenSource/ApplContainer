import csv
import os
import unittest


@unittest.skipUnless(os.getenv('APPL_TEST_URL'), 'Requires a running test instance with test_input')
class ExplorerTest(unittest.TestCase):
    def test_selecting_read_only_and_editable_rows_keeps_the_grid_in_place(self):
        from playwright.sync_api import expect, sync_playwright

        executable = os.getenv('APPL_TEST_BROWSER')
        with sync_playwright() as playwright, playwright.chromium.launch(executable_path=executable) as browser:
            page = browser.new_page(viewport={'width': 920, 'height': 840})
            base = os.environ['APPL_TEST_URL'].rstrip('/')
            page.goto(base + '/login')
            page.fill('[name=username]', os.getenv('APPL_TEST_USER', 'admin'))
            page.fill('[name=password]', os.getenv('APPL_TEST_PASSWORD', 'admin'))
            page.press('[name=password]', 'Enter')
            page.wait_for_url(base + '/')

            # 공용 예제 계정과 권한은 변경하지 않고 화면에서만 일반 사용자의 조회 결과를 재현
            def member(route):
                response = route.fetch()
                route.fulfill(response=response, body=response.text().replace('data-admin="true"', 'data-admin="false"'))

            def grants(route):
                response = route.fetch()
                body = response.json()
                body['page']['canInsert'] = False
                for row in body['page']['rows']:
                    row['editable'] = row['key'] == 'S001'
                route.fulfill(response=response, json=body)

            page.route('**/crud', member)
            page.route('**/api/tables/*/grid*', grants)
            page.goto(base + '/crud')
            page.select_option('#table-selector', label='test_input')
            expect(page.locator('#table-summary')).to_contain_text('test_input')
            grid = page.locator('#grid')
            expect(grid).to_have_attribute('aria-busy', 'false')
            label = grid.locator('[col-id="row-permission"] .column-label > :first-child')
            expect(label).to_have_text('내 권한')
            self.assertTrue(label.evaluate('el => el.scrollWidth <= el.clientWidth'))
            top = grid.bounding_box()['y']
            for key, editable in (('C001', False), ('S001', True), ('K001', False)):
                cell = grid.locator('.ag-cell[col-id="c0"]').filter(has_text=key)
                cell.dblclick()
                for button in ('#edit', '#delete'):
                    expect(page.locator(button)).to_be_visible()
                    expect(page.locator(button)).to_be_enabled(enabled=editable)
                self.assertEqual(top, grid.bounding_box()['y'])

    def test_comments_label_columns_without_changing_their_identity(self):
        from playwright.sync_api import expect, sync_playwright

        executable = os.getenv('APPL_TEST_BROWSER')
        with sync_playwright() as playwright, playwright.chromium.launch(executable_path=executable) as browser:
            page = browser.new_page()

            def comments(route):
                # Exercise duplicate and blank comments without altering the shared test table.
                response = route.fetch()
                body = response.json()
                metadata = body['details']['metadata']
                if metadata['name'] == 'test_input':
                    for column in metadata['columns']:
                        column['comment'] = '  ' if column['name'] == 'amount' else ' 항목 '
                route.fulfill(response=response, json=body)

            page.route('**/api/tables/*/grid*', comments)
            page.goto(os.environ['APPL_TEST_URL'].rstrip('/') + '/login')
            page.fill('[name=username]', os.getenv('APPL_TEST_USER', 'admin'))
            page.fill('[name=password]', os.getenv('APPL_TEST_PASSWORD', 'admin'))
            page.press('[name=password]', 'Enter')
            for path in ('/', '/crud'):
                if path != '/':
                    page.click('a[href="/crud"]')
                page.select_option('#table-selector', label='test_input')
                expect(page.locator('#table-summary')).to_contain_text('test_input')
                expect(page.locator('#grid')).to_have_attribute('aria-busy', 'false')
                headers = page.locator('#grid .column-label')
                expect(headers).to_have_text(['항목', '항목', 'amount'])
                headers.nth(1).hover()
                expect(page.locator('.ag-tooltip')).to_have_text('note · TEXT')
                page.fill('#search', 'S001')
                expect(page.locator('#grid .ag-row')).to_have_count(1)
                with page.expect_download() as download:
                    page.click('#csv')
                with download.value.path().open(encoding='utf-8-sig', newline='') as file:
                    reader = csv.reader(file)
                    self.assertEqual(['code', 'note', 'amount'], next(reader))
                    self.assertEqual(['S001', 'SQL 입력', '25.75'], next(reader))

    def test_double_click_fits_a_column_in_both_directions(self):
        from playwright.sync_api import expect, sync_playwright

        executable = os.getenv('APPL_TEST_BROWSER')
        with sync_playwright() as playwright, playwright.chromium.launch(executable_path=executable) as browser:
            page = browser.new_page()
            page.goto(os.environ['APPL_TEST_URL'].rstrip('/') + '/login')
            page.fill('[name=username]', os.getenv('APPL_TEST_USER', 'admin'))
            page.fill('[name=password]', os.getenv('APPL_TEST_PASSWORD', 'admin'))
            page.press('[name=password]', 'Enter')

            header = page.locator('#grid .ag-header-cell[col-id="c0"]')
            handle = header.locator('.ag-header-cell-resize')

            def drag(delta):
                box = handle.bounding_box()
                x, y = box['x'] + box['width'] / 2, box['y'] + box['height'] / 2
                page.mouse.move(x, y)
                page.mouse.down()
                page.mouse.move(x + delta, y, steps=5)
                page.mouse.up()

            def check_fit():
                expect(page.locator('#grid .ag-row')).to_have_count(1)
                expect(page.locator('#grid .ag-cell[col-id="c0"]')).to_have_text('S001')
                handle.dblclick()
                fitted = header.bounding_box()['width']
                drag(160)
                self.assertGreater(header.bounding_box()['width'], fitted)
                handle.dblclick()
                self.assertEqual(header.bounding_box()['width'], fitted)
                drag(-60)
                self.assertLess(header.bounding_box()['width'], fitted)
                handle.dblclick()
                self.assertEqual(header.bounding_box()['width'], fitted)
                expect(header.locator('.ag-header-cell-filter-button')).to_be_visible()
                return fitted

            for path in ('/', '/crud'):
                if path != '/':
                    page.click('a[href="/crud"]')
                page.select_option('#table-selector', label='test_input')
                expect(page.locator('#table-summary')).to_contain_text('test_input')
                expect(page.locator('#grid')).to_have_attribute('aria-busy', 'false')
                page.fill('#search', 'S001')
                check_fit()

            page.click('a[href="/query"]')
            page.locator('#sql-editor[data-editor-ready="true"] .view-lines').click()
            page.keyboard.insert_text("SELECT code AS x, note FROM test_input WHERE code = 'S001'")
            page.click('#run-query')
            self.assertLess(check_fit(), 120)

    def test_cells_are_read_only_and_rows_can_be_edited_in_data_editor(self):
        from playwright.sync_api import expect, sync_playwright

        executable = os.getenv('APPL_TEST_BROWSER')
        with sync_playwright() as playwright, playwright.chromium.launch(executable_path=executable) as browser:
            page = browser.new_page()
            page.goto(os.environ['APPL_TEST_URL'].rstrip('/') + '/login')
            page.fill('[name=username]', os.getenv('APPL_TEST_USER', 'admin'))
            page.fill('[name=password]', os.getenv('APPL_TEST_PASSWORD', 'admin'))
            page.press('[name=password]', 'Enter')

            def find_row():
                page.select_option('#table-selector', label='test_input')
                expect(page.locator('#table-summary')).to_contain_text('test_input')
                expect(page.locator('#grid')).to_have_attribute('aria-busy', 'false')
                page.fill('#search', 'S001')
                expect(page.locator('#grid .ag-row')).to_have_count(1)
                return page.locator('#grid .ag-cell[col-id="c1"]')

            changes = []

            def guard(route):
                if route.request.method == 'GET':
                    route.continue_()
                else:
                    changes.append(route.request.method)
                    route.abort()

            page.route('**/api/tables/**', guard)
            note = find_row()
            expect(note).to_have_text('SQL 입력')
            expect(page.locator('#upload-toggle')).to_have_count(0)
            editor = page.locator('#grid .ag-cell-editor, #grid .ag-popup-editor, #grid .ag-cell-inline-editing')
            note.dblclick()
            expect(editor).to_have_count(0)
            for key in ('F2', 'Enter', 'x', 'Delete', 'Control+v'):
                note.press(key)
                expect(editor).to_have_count(0)
            page.click('#search')
            expect(note).to_have_text('SQL 입력')
            page.click('a[href="/crud"]')
            find_row().click()
            page.click('#edit')
            expect(page.locator('#form-target')).to_contain_text('S001')
            expect(page.get_by_label('note 값')).to_be_editable()
            page.click('#close-form')
            self.assertEqual([], changes)
