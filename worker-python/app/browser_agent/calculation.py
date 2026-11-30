"""Small, bounded decimal arithmetic over typed workflow bindings; never eval."""
import ast
import re
from decimal import Decimal, DecimalException, localcontext, ROUND_HALF_UP


def expression_tree(expression, names):
    if not isinstance(expression,str) or not 1 <= len(expression) <= 300:
        raise ValueError('计算表达式长度不合法')
    try: tree=ast.parse(expression,mode='eval')
    except (SyntaxError,ValueError): raise ValueError('计算表达式无效') from None
    nodes=list(ast.walk(tree))
    if len(nodes)>64:raise ValueError('计算表达式过于复杂')
    for node in nodes:
        if isinstance(node,ast.Name):
            if node.id not in names:raise ValueError('计算必须引用已绑定的输入：'+node.id)
        elif isinstance(node,ast.Constant):
            if type(node.value) not in (int,float) or len(str(node.value))>40:
                raise ValueError('计算常量无效')
        elif not isinstance(node,(ast.Expression,ast.BinOp,ast.UnaryOp,ast.Add,ast.Sub,ast.Mult,ast.Div,ast.UAdd,ast.USub,ast.Load)):
            raise ValueError('计算只支持数字、绑定变量及加减乘除')
    return tree.body


def number(value):
    text=str(value).strip()
    if len(text)>80 or not re.fullmatch(r'[+-]?(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?',text):
        raise ValueError('计算输入必须是明确数字，不能使用缺失值或混合单位')
    return Decimal(text.replace(',',''))


def calculate(expression, bindings, decimal_places):
    if type(decimal_places) is not int or not 0 <= decimal_places <= 12:
        raise ValueError('计算小数位须为0到12')
    tree=expression_tree(expression,bindings)
    def read(node):
        if isinstance(node,ast.Name):return number(bindings[node.id])
        if isinstance(node,ast.Constant):return Decimal(str(node.value))
        if isinstance(node,ast.UnaryOp):return -read(node.operand) if isinstance(node.op,ast.USub) else read(node.operand)
        a,b=read(node.left),read(node.right)
        if isinstance(node.op,ast.Add):return a+b
        if isinstance(node.op,ast.Sub):return a-b
        if isinstance(node.op,ast.Mult):return a*b
        return a/b
    try:
        with localcontext() as ctx:
            ctx.prec=64
            result=read(tree).quantize(Decimal(1).scaleb(-decimal_places),rounding=ROUND_HALF_UP)
            if not result.is_finite():raise ValueError('计算结果非有限数字')
            return format(result,'f')
    except DecimalException:raise ValueError('计算失败：输入超出范围或除数为零') from None
