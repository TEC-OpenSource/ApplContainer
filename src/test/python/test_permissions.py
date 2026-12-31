import os
import unittest


@unittest.skipUnless(os.getenv('APPL_TEST_URL'), 'Requires a running test instance with test_input')
class PermissionTest(unittest.TestCase):
    def test_account_status_is_separate_from_the_block_reason(self):
        from playwright.sync_api import expect, sync_playwright

        executable = os.getenv('APPL_TEST_BROWSER')
        with sync_playwright() as playwright, playwright.chromium.launch(executable_path=executable) as browser:
            page = browser.new_page()
            base = os.environ['APPL_TEST_URL'].rstrip('/')
            page.goto(base + '/login')
            page.fill('[name=username]', os.getenv('APPL_TEST_USER', 'admin'))
            page.fill('[name=password]', os.getenv('APPL_TEST_PASSWORD', 'admin'))
            page.press('[name=password]', 'Enter')
            page.wait_for_url(base + '/')
            users = [
                dict(username=name, active=active, imEmployed=employed, imRetired=retired,
                     imManaged=True, attributes={}, role='USER')
                for name, active, employed, retired in (
                    ('10001', True, True, False), ('10002', False, True, False),
                    ('10003', True, False, True), ('10004', False, False, False))
            ]
            page.route('**/api/admin/users', lambda route: route.fulfill(json=users))
            page.goto(base + '/users')
            current = page.locator('#account-list')
            deleted = page.locator('#deleted-account-list')
            expect(current.locator('tr')).to_have_count(2)
            expect(deleted.locator('tr')).to_have_count(2)
            for name, status in (('10001', '활성'), ('10002', '비활성')):
                row = current.locator('tr').filter(has_text=name)
                expect(row.get_by_role('cell', name=status, exact=True)).to_be_visible()
            for name, reason in (('10003', '퇴직'), ('10004', '로그인 차단')):
                row = deleted.locator('tr').filter(has_text=name)
                expect(row.get_by_role('cell', name='비활성', exact=True)).to_be_visible()
                expect(row.get_by_role('cell', name=reason, exact=True)).to_be_visible()
                row.locator('button').click()
                expect(page.locator('#account-active')).to_be_disabled()
                expect(page.locator('#account-active')).not_to_be_checked()
                page.click('#account-cancel')

    def test_active_candidates_and_compact_grant_controls(self):
        from playwright.sync_api import expect, sync_playwright

        executable = os.getenv('APPL_TEST_BROWSER')
        with sync_playwright() as playwright, playwright.chromium.launch(executable_path=executable) as browser:
            page = browser.new_page()
            base = os.environ['APPL_TEST_URL'].rstrip('/')
            page.goto(base + '/login')
            page.fill('[name=username]', os.getenv('APPL_TEST_USER', 'admin'))
            page.fill('[name=password]', os.getenv('APPL_TEST_PASSWORD', 'admin'))
            page.press('[name=password]', 'Enter')
            page.wait_for_url(base + '/')

            # Keep the inactive grant available to revoke without writing to the test database.
            permissions = {
                'users': [
                    {'id': 1, 'name': '10001', 'active': True, 'role': 'USER'},
                    {'id': 2, 'name': '10002', 'active': False, 'role': 'USER'},
                    {'id': 3, 'name': '10003', 'active': True, 'role': 'USER'},
                    {'id': 4, 'name': '10004', 'active': False, 'role': 'USER'},
                    {'id': 5, 'name': 'admin', 'active': True, 'role': 'ADMIN'}
                ],
                'tableUsers': [1, 2], 'publicRead': False, 'editMode': 'ROW',
                'rowGrants': [{'userId': 1, 'key': 'S001'}],
                'mappings': [], 'attributes': [], 'legacyAssignments': 0
            }
            page.route('**/api/admin/tables/*/permissions', lambda route: route.fulfill(json=permissions))
            page.goto(base + '/tables')
            page.select_option('#table-selector', label='test_input')
            expect(page.locator('#table-summary')).to_contain_text('test_input')
            page.click('#user-search')
            expect(page.locator('#user-options li')).to_have_text(['10003'])
            page.press('#user-search', 'Escape')
            expect(page.locator('#row-user option')).to_have_text(['10001'])
            expect(page.get_by_role('button', name='10002 (비활성) 권한 해제')).to_be_enabled()

            for width in (1140, 390):
                page.set_viewport_size({'width': width, 'height': 860})
                for group in ('#read-list', '#row-grants'):
                    item = page.locator(group + ' li').first
                    label = item.locator('span').bounding_box()
                    button = item.locator('button').bounding_box()
                    self.assertTrue(0 < button['x'] - label['x'] - label['width'] <= 20)
                mode = page.locator('#edit-mode').bounding_box()
                section = page.locator('#row-section').bounding_box()
                self.assertGreaterEqual(section['y'] - mode['y'] - mode['height'], 12)
