import os
import unittest


@unittest.skipUnless(os.getenv('APPL_TEST_URL'), 'Requires a running test instance with test_input')
class ExplorerTest(unittest.TestCase):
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
