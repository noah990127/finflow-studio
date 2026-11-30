"""Explicit confirmation constraints take precedence over the session's AUTO default."""
import re


def requires_confirmation(goal: str) -> bool:
    text = re.sub(r'\s+', ' ', goal).lower()
    return any(re.search(pattern, text) for pattern in (
        r'(?:发送|提交|付款|支付|删除|发布|操作)前[^。；;\n]{0,90}(?:确认|同意|批准|审批)',
        r'(?:获得|得到|等待|经过|收到|经我|经用户|待我)[^。；;\n]{0,40}(?:确认|同意|批准|审批)[^。；;\n]{0,25}(?:后|再|才)',
        r'(?:未经|没有|未获)[^。；;\n]{0,30}(?:确认|同意|批准)[^。；;\n]{0,20}(?:不得|不能|不要|禁止)',
        r'(?:不要|禁止|不得)自动(?:发送|提交|付款|支付|删除|发布)',
        r'(?:ask|wait|obtain|require|get)[^.;\n]{0,70}(?:my|user|human|explicit)[^.;\n]{0,30}(?:approval|confirmation|consent)',
        r'(?:approval|confirmation|consent)[^.;\n]{0,35}before[^.;\n]{0,30}(?:send|submit|pay|publish|delet)',
        r'(?:do not|never|don.t)[^.;\n]{0,40}(?:send|submit|pay|publish|delete)[^.;\n]{0,35}(?:until|without)[^.;\n]{0,25}(?:confirm|approv|consent)',
    ))
