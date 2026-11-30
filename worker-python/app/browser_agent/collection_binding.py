"""Bounded read-only collection over a typed current-run list."""
from .dataflow import document, schema
from .query_binding import validate_query

MAX_ITEMS = 20


def contract(values, args):
    validate_query(args['base_url'], args['query_key'])
    source = values.reference_schema(document(args['binding_json']))
    if source.get('type') != 'array' or not 1 <= source.get('minItems', 0) <= source.get('maxItems', 0) <= MAX_ITEMS:
        raise ValueError('批量读取必须绑定已声明 minItems/maxItems（1–20）的非空数组')
    field = source.get('items', {})
    path = args.get('item_path', [])
    if not isinstance(path, list) or len(path) > 10 or any(not isinstance(part, str) for part in path):
        raise ValueError('列表元素的字段路径必须为最多10项的字段名')
    for part in path:
        if field.get('type') != 'object' or part not in field.get('required', []) or part not in field.get('properties', {}):
            raise ValueError('搜索词字段必须是列表元素的必填字段')
        field = field['properties'][part]
    if field.get('type') != 'string':
        raise ValueError('批量读取搜索词必须为字符串')
    instruction = args.get('instruction', '')
    if not isinstance(instruction, str) or not 1 <= len(instruction) <= 4000:
        raise ValueError('批量读取提取提示词不能为空或超过4000字符')
    output = schema(document(args['output_schema_json']))
    return {'type':'array','minItems':source['minItems'],'maxItems':source['maxItems'],
            'items':{'type':'object','properties':{'query':{'type':'string'},'value':output},
                     'required':['query','value'],'additionalProperties':False}}


def terms(items, path):
    if not isinstance(items,list) or not 1 <= len(items) <= MAX_ITEMS:
        raise ValueError('本轮列表数量超出批量读取范围')
    result=[]
    for item in items:
        for part in path:
            item=item[part]
        if not isinstance(item,str) or not item.strip() or len(item)>2000:
            raise ValueError('本轮列表中存在无效搜索词')
        result.append(item)
    return result
