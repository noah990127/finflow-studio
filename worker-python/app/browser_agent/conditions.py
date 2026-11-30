"""Explicit, read-only page conditions preserved in successful workflow actions."""


def validate_conditions(args):
    conditions = [args.get('when_visible'), args.get('unless_visible')]
    if any(conditions) and args.get('effect') != 'read':
        raise ValueError('页面条件只能用于导航或界面整理，不能跳过对外提交')
    for text in conditions:
        if text is not None and (not isinstance(text, str) or not text.strip() or len(text) > 200):
            raise ValueError('页面条件必须是1到200字的明确可见文字')


def skip_reason(args, state):
    validate_conditions(args)
    if not args.get('when_visible') and not args.get('unless_visible'):
        return None
    dom = getattr(state, 'dom_state', None)
    selectors = getattr(dom, 'selector_map', None)
    if selectors is None:
        raise ValueError('当前页面不可读取，不能判断操作条件')
    labels = set()
    for node in selectors.values():
        attrs = getattr(node, 'attributes', {}) or {}
        labels.update(str(attrs[key]).strip() for key in ('aria-label', 'placeholder', 'title') if attrs.get(key))
        reader = getattr(node, 'get_all_children_text', None)
        if reader:
            labels.add(reader().strip())
    if args.get('unless_visible') and args['unless_visible'].strip() in labels:
        return '目标界面已就绪，跳过重复导航'
    if args.get('when_visible') and args['when_visible'].strip() not in labels:
        return '本轮无需该界面整理步骤'
    return None
