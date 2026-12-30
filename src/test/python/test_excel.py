import os
import tempfile
import unittest
from pathlib import Path
from xml.etree import ElementTree
from zipfile import ZipFile


def add_formula(source, target, keep_result):
    # Keep the downloaded amount (25.75) even though evaluating the expression would yield 2.
    ns = '{http://schemas.openxmlformats.org/spreadsheetml/2006/main}'
    with ZipFile(source) as original, ZipFile(target, 'w') as output:
        for name in original.namelist():
            content = original.read(name)
            if name == 'xl/worksheets/sheet1.xml':
                sheet = ElementTree.fromstring(content)
                amount = sheet.find(f".//{ns}c[@r='C2']")
                formula = ElementTree.Element(ns + 'f')
                formula.text = '1+1'
                amount.insert(0, formula)
                if not keep_result:
                    amount.remove(amount.find(ns + 'v'))
                content = ElementTree.tostring(sheet, encoding='utf-8')
            output.writestr(name, content)


@unittest.skipUnless(os.getenv('APPL_TEST_URL'), 'Requires a running test instance with test_input')
class ExcelTest(unittest.TestCase):
    def test_downloads_open_in_upload_preview(self):
        from playwright.sync_api import expect, sync_playwright

        executable = os.getenv('APPL_TEST_BROWSER')
        with sync_playwright() as playwright, playwright.chromium.launch(executable_path=executable) as browser:
            page = browser.new_page()
            page.goto(os.environ['APPL_TEST_URL'].rstrip('/') + '/login')
            page.fill('[name=username]', os.getenv('APPL_TEST_USER', 'admin'))
            page.fill('[name=password]', os.getenv('APPL_TEST_PASSWORD', 'admin'))
            page.press('[name=password]', 'Enter')

            def table(path):
                page.click(f'a[href="{path}"]')
                page.select_option('#table-selector', label='test_input')
                expect(page.locator('#table-summary')).to_contain_text('test_input')

            with tempfile.TemporaryDirectory() as directory:
                files = []
                for path in ('/', '/crud', '/query'):
                    if path == '/query':
                        page.click('a[href="/query"]')
                        page.locator('#sql-editor[data-editor-ready="true"] .view-lines').click()
                        page.keyboard.insert_text("SELECT code, note, amount FROM test_input WHERE code = 'S001'")
                        page.click('#run-query')
                        expect(page.locator('#result-count')).to_contain_text('1행')
                    else:
                        table(path)
                        page.fill('#search', 'S001')
                        expect(page.locator('#grid .ag-row')).to_have_count(1)
                    with page.expect_download() as download:
                        page.click('#excel-download')
                    name = 'query-result.xlsx' if path == '/query' else 'test_input.xlsx'
                    self.assertEqual(name, download.value.suggested_filename)
                    target = Path(directory) / (str(len(files)) + name)
                    download.value.save_as(target)
                    files.append(target)

                table('/crud')
                toggle = page.locator('#insert + #upload-toggle')
                expect(toggle).to_have_attribute('aria-expanded', 'false')
                expect(page.locator('#upload-panel')).to_be_hidden()
                toggle.click()
                expect(toggle).to_have_attribute('aria-expanded', 'true')
                expect(page.locator('#choose-xlsx')).to_be_visible()
                expect(page.locator('#excel-import')).to_be_disabled()
                page.set_input_files('#xlsx', files[0])
                toggle.click()
                expect(page.locator('#upload-panel')).to_be_hidden()
                page.click('#crud-sql-tab')
                expect(toggle).to_be_hidden()
                page.click('#crud-form-tab')
                toggle.click()
                expect(page.locator('#xlsx-name')).to_have_text(files[0].name)
                notice = page.locator('#excel-formulas')
                for cached in (True, False):
                    target = Path(directory) / f'formula-{cached}.xlsx'
                    add_formula(files[0], target, cached)
                    page.set_input_files('#xlsx', target)
                    page.click('#excel-import')
                    expect(notice).to_contain_text('수식 셀 1개')
                    expect(notice).to_contain_text('마지막으로 저장된 계산 결과')
                    if cached:
                        expect(page.locator('#excel-preview-data')).to_contain_text('"amount":"25.75"')
                        expect(page.locator('#excel-confirm')).to_be_enabled()
                    else:
                        expect(page.locator('#excel-preview-data')).to_contain_text('저장된 계산 결과가 없습니다')
                        expect(page.locator('#excel-confirm')).to_be_disabled()
                    page.click('#excel-cancel')
                    expect(notice).to_be_hidden()
                for target in files:
                    page.set_input_files('#xlsx', target)
                    page.click('#excel-import')
                    expect(page.locator('#excel-summary')).to_contain_text('등록 예정 1행')
                    expect(notice).to_be_hidden()
                    expect(page.locator('#excel-preview-data')).to_contain_text('"code":"S001"')
                    expect(page.locator('#excel-preview-data')).to_contain_text('"amount":"25.75"')
                    page.click('#excel-cancel')
