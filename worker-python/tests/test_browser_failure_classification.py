import pytest

from app.browser_agent.interaction import provider_failure, unsuccessful_result


@pytest.mark.parametrize('error,code', [
    ('Error code: 402 - Insufficient Balance secret', 'MODEL_QUOTA_EXHAUSTED'),
    ('insufficient_quota secret', 'MODEL_QUOTA_EXHAUSTED'),
    ('Error code: 401 invalid_api_key secret', 'MODEL_AUTH_FAILED'),
    ('Error code: 429 rate_limit_exceeded secret', 'MODEL_RATE_LIMITED'),
])
def test_provider_failures_are_actionable_and_do_not_expose_raw_details(error, code):
    failure = unsuccessful_result([None, error])
    assert failure.code == code
    assert 'secret' not in str(failure)
    assert provider_failure(error).code == code


def test_recovered_provider_error_does_not_override_terminal_business_result():
    assert unsuccessful_result(['Error code: 402', None]).code == 'OUTCOME_NOT_VERIFIED'
    assert unsuccessful_result(['Error code: 402'], terminal_done=True).code == 'OUTCOME_NOT_VERIFIED'
    assert provider_failure('page unavailable') is None
