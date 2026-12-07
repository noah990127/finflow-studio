"""Capture the element from the same cached selector map used by native dispatch.

The SDK's end-of-batch history snapshot can omit elements after a navigation.
Never reconstruct an element from a click coordinate or a later page.
"""
import copy


async def capture_element(browser, action):
    if not isinstance(action, dict) or len(action)!=1:
        return None
    name,args=next(iter(action.items()))
    if name not in {'workflow_click','workflow_fill','workflow_attach','click','input','scroll','select_dropdown','dropdown_options'} or type(args.get('index')) is not int:
        return None
    try:
        node=await browser.get_element_by_index(args['index'])
        if node is None:
            return None
        from browser_use.dom.views import DOMInteractedElement
        element=copy.deepcopy(DOMInteractedElement.load_from_enhanced_dom_tree(node).to_dict())
        attributes=element.get('attributes') or {}
        if attributes.get('type','').lower()=='password':
            return None
        # Never persist entered values with the operation receipt.
        attributes.pop('value',None)
        element['attributes']=attributes
        return {'index':args['index'],'tool':name,'element':element}
    except (AttributeError,TypeError,ValueError):
        # The action can still succeed, but without evidence it cannot be frozen.
        return None


def receipt_element(metadata, name, args):
    receipt=metadata.get('elementReceipt')
    if not isinstance(receipt,dict) or receipt.get('tool')!=name or receipt.get('index')!=args.get('index'):
        return None
    element=receipt.get('element')
    if not isinstance(element,dict) or not all(k in element for k in ('node_id','backend_node_id','node_name','x_path','element_hash')):
        return None
    return copy.deepcopy(element)
