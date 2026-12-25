"""Use a local QA list for filtering assertions, even on a fresh install without public lists."""
from contextlib import contextmanager
import json


@contextmanager
def local_filter_list(ux, helper, subscription, cleanup_errors):
    labels = ux.resource_strings('values')
    helper.filter_settings()
    master_card = helper.card(labels['ui_ad_filtering'])
    master_switch, _ = helper.named_switch(master_card, labels['ui_ad_filtering'])
    assert master_switch is not None, 'Filtering master switch missing'
    original_filtering = master_switch.get('checked') == 'true'
    scenario_error = None
    submitted = added = False

    def reopen_filter_settings():
        # A failed add or deletion can leave a dialog above the browser. Each recovery
        # action starts from a fresh window, even when the preceding action failed.
        ux.adb('shell', 'am', 'force-stop', ux.PACKAGE)
        ux.launch()
        helper.filter_settings()

    def remove_subscription():
        if not submitted:
            return
        reopen_filter_settings()
        try:
            helper.card(subscription)
        except AssertionError as error:
            if added or str(error) != 'Card missing: ' + subscription:
                raise
            return
        helper.card_action(subscription, labels['cd_delete'])
        helper.confirm_delete()
        helper.filter_idle(subscription)
        try:
            helper.card(subscription)
        except AssertionError as error:
            if str(error) != 'Card missing: ' + subscription:
                raise
            return
        raise AssertionError('Subscription remained after cleanup: ' + subscription)

    def restore_master_filter():
        reopen_filter_settings()
        helper.set_switch(labels['ui_ad_filtering'], original_filtering, wait_for_filter=True)
        helper.filter_idle(subscription)

    try:
        helper.set_switch(labels['ui_ad_filtering'], True)
        helper.filter_idle(timeout=300)
        ux.tap(labels['filter_add_action'], wait_for=labels['ui_add_filter_list'])
        helper.input(0, subscription)
        helper.input(1, helper.base + '__filter-list')
        helper.back()
        submitted = True
        ux.tap(labels['ui_add']); ux.expect(labels['ui_ad_filter_settings'], timeout=20)
        helper.filter_idle(subscription)
        added = True

        yield
    except BaseException as error:
        scenario_error = error
        raise
    finally:
        cleanup_errors.extend(ux.run_cleanup([
            ('remove-subscription', remove_subscription),
            ('restore-master-filtering', restore_master_filter),
        ]))
        if cleanup_errors and scenario_error is None:
            raise AssertionError('Filter cleanup failed: ' + json.dumps(cleanup_errors, ensure_ascii=False))
