import os
import tempfile
import unittest
from pathlib import Path
from xml.etree import ElementTree
from zipfile import ZipFile


def add_formula(source, target, keep_result, text_column=False, error=None):
    # Keep the downloaded amount (25.75) even though evaluating the expression would yield 2.
    ns = '{http://schemas.openxmlformats.org/spreadsheetml/2006/main}'
    with ZipFile(source) as original, ZipFile(target, 'w') as output:
        for name in original.namelist():
            content = original.read(name)
            if name == 'xl/worksheets/sheet1.xml':
                sheet = ElementTree.fromstring(content)
                cell = sheet.find(f".//{ns}c[@r='C2']")
                if text_column:
                    value = cell.find(ns + 'v').text
                    cell = sheet.find(f".//{ns}c[@r='B2']")
                    cell.clear()
                    cell.set('r', 'B2')
                    ElementTree.SubElement(cell, ns + 'v').text = value
                formula = ElementTree.Element(ns + 'f')
                formula.text = 'NA()' if error else '1+1'
                cell.insert(0, formula)
                if error:
                    cell.set('t', 'e')
                    cell.find(ns + 'v').text = error
                if not keep_result:
                    cell.remove(cell.find(ns + 'v'))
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
                # 같은 테이블을 다시 선택하면 이전 요약이 남아 있어도 표를 다시 불러온다.
                expect(page.locator('#grid')).to_have_attribute('aria-busy', 'false')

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
                conversions = page.locator('#excel-conversions')
                target = Path(directory) / 'text-formula.xlsx'
                add_formula(files[0], target, True, text_column=True)
                page.set_input_files('#xlsx', target)
                page.click('#excel-import')
                expect(conversions.locator('summary')).to_contain_text('컬럼 타입에 맞춰 변환한 셀 1개')
                expect(conversions.locator('pre')).to_be_visible()
                expect(conversions.locator('pre')).to_contain_text('2행 · note (TEXT)')
                expect(conversions.locator('pre')).to_contain_text('→ "25.75"')
                expect(page.locator('#excel-preview-data')).to_contain_text('"note":"25.75"')
                page.click('#excel-cancel')
                expect(conversions).to_be_hidden()
                for cached in (True, False):
                    target = Path(directory) / f'formula-{cached}.xlsx'
                    add_formula(files[0], target, cached)
                    page.set_input_files('#xlsx', target)
                    page.click('#excel-import')
                    expect(notice).to_contain_text('수식 셀 1개')
                    expect(notice).to_contain_text('마지막으로 저장된 계산 결과')
                    expect(conversions).to_be_hidden()
                    if cached:
                        expect(page.locator('#excel-preview-data')).to_contain_text('"amount":"25.75"')
                        expect(page.locator('#excel-confirm')).to_be_enabled()
                    else:
                        expect(page.locator('#excel-preview-data')).to_contain_text('저장된 계산 결과가 없습니다')
                        expect(page.locator('#excel-confirm')).to_be_disabled()
                    page.click('#excel-cancel')
                    expect(notice).to_be_hidden()
                nulls = page.locator('#excel-nulls')
                for required in (False, True):
                    target = Path(directory) / f'error-{required}.xlsx'
                    add_formula(files[0], target, True, text_column=required, error='#N/A')
                    page.set_input_files('#xlsx', target)
                    page.click('#excel-import')
                    expect(notice).to_contain_text('수식 셀 1개')
                    if required:
                        expect(nulls).to_be_hidden()
                        expect(page.locator('#excel-preview-data')).to_contain_text('#N/A')
                        expect(page.locator('#excel-preview-data')).to_contain_text('NOT NULL')
                        expect(page.locator('#excel-confirm')).to_be_disabled()
                    else:
                        expect(nulls.locator('summary')).to_contain_text('NULL로 변환할 셀 1개')
                        expect(nulls.locator('pre')).to_contain_text('2행 · amount (DECIMAL) · "#N/A" → NULL')
                        expect(page.locator('#excel-preview-data')).to_contain_text('"amount":null')
                        expect(page.locator('#excel-confirm')).to_be_enabled()
                    page.click('#excel-cancel')
                for target in files:
                    page.set_input_files('#xlsx', target)
                    page.click('#excel-import')
                    expect(page.locator('#excel-summary')).to_contain_text('등록 예정 1행')
                    expect(notice).to_be_hidden()
                    expect(nulls).to_be_hidden()
                    expect(page.locator('#excel-preview-data')).to_contain_text('"code":"S001"')
                    expect(page.locator('#excel-preview-data')).to_contain_text('"amount":"25.75"')
                    page.click('#excel-cancel')
