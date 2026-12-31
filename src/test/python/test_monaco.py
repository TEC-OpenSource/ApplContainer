import os
import unittest


@unittest.skipUnless(os.getenv('APPL_TEST_URL'), 'Requires a running test instance with test_input')
class MonacoTest(unittest.TestCase):
    def test_query_to_data_editor(self):
        from playwright.sync_api import expect, sync_playwright

        errors = []
        executable = os.getenv('APPL_TEST_BROWSER')
        with sync_playwright() as playwright, playwright.chromium.launch(executable_path=executable) as browser:
            page = browser.new_page()
            page.on('pageerror', lambda error: errors.append(str(error)))
            page.on('console', lambda message: errors.append(message.text) if message.type == 'error' else None)
            page.goto(os.environ['APPL_TEST_URL'].rstrip('/') + '/login')
            page.fill('[name=username]', os.getenv('APPL_TEST_USER', 'admin'))
            page.fill('[name=password]', os.getenv('APPL_TEST_PASSWORD', 'admin'))
            page.press('[name=password]', 'Enter')

            def enter_sql(selector, sql):
                # Calling getEditors() during module loading initializes incomplete services.
                lines = page.locator(selector + '[data-editor-ready="true"] .view-lines')
                lines.click()
                page.keyboard.insert_text(sql)
                bar = page.locator('.panel-bar:has(.editor-toggle)')
                toggle = bar.locator('.editor-toggle')

                def header_layout():
                    return [item.bounding_box() for item in (bar, bar.locator('h2'), toggle)]

                expanded = header_layout()
                toggle.click()
                expect(toggle).to_have_attribute('aria-expanded', 'false')
                expect(page.locator(selector)).to_be_hidden()
                self.assertEqual(expanded, header_layout())
                toggle.press('Enter')
                expect(toggle).to_have_attribute('aria-expanded', 'true')
                expect(lines).to_have_text(sql)
                self.assertEqual(expanded, header_layout())

            for _ in range(2):
                page.click('a[href="/query"]')
                enter_sql('#sql-editor', "SELECT code FROM test_input WHERE code = 'S001'")
                page.click('#run-query')
                expect(page.locator('#query-results .ag-cell')).to_have_text('S001')
                expect(page.locator('#sql-editor')).to_be_hidden()
                page.get_by_role('button', name='편집기 펼치기').click()
                expect(page.locator('#sql-editor .view-lines')).to_contain_text('S001')
                expect(page.locator('#query-results .ag-cell')).to_have_text('S001')

                page.click('a[href="/crud"]')
                page.select_option('#table-selector', label='test_input')
                expect(page.locator('#table-summary')).to_contain_text('test_input')
                page.click('#crud-sql-tab')
                enter_sql('#crud-sql-editor', "UPDATE test_input SET amount = 30.00 WHERE code = 'S001'")
                page.click('#crud-sql-preview')
                expect(page.locator('#crud-sql-details')).to_contain_text('S001')
                page.click('#crud-sql-cancel')
                self.assertEqual([], errors)
