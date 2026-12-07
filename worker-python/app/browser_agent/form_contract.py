"""Logical business fields independent of exploratory UI controls and DOM handles."""
from dataclasses import dataclass
import json

@dataclass
class Slot:
    receipt: object
    ref: dict
    value: str

class BusinessForm:
    def __init__(self, values):
        self.values=values
        self.slots={}
        self.lookups=set()

    def classify(self,receipt,ref):
        # A search box is auxiliary only when the same business input already
        # has a real destination. A search alone can never satisfy a slot.
        value=self.values.resolve(ref)
        auxiliary=bool(getattr(receipt,'lookup',False)) and any(s.value==value for s in self.slots.values())
        return "lookup" if auxiliary else "field"

    def key(self, receipt, ref):
        physical=getattr(receipt,'identity',None)
        label=getattr(receipt,'label','')
        scope=getattr(receipt,'scope',None)
        if label:
            return ('logical',scope or (physical[0] if physical else None),label.casefold())
        return ('physical',physical or json.dumps(ref,sort_keys=True))

    def prepare(self,receipt,ref):
        kind=self.classify(receipt,ref)
        if kind=='lookup':return kind,None
        key=self.key(receipt,ref)
        prior=self.slots.get(key)
        if prior is not None and prior.value!=self.values.resolve(ref):
            raise ValueError("实际业务字段已有不同的绑定值；未覆盖，请核对原业务输入")
        # Prevent reassigning a physical node to a different logical input.
        physical=getattr(receipt,'identity',None)
        for slot in self.slots.values():
            if physical and physical==getattr(slot.receipt,'identity',None) and slot.value!=self.values.resolve(ref):
                raise ValueError("实际输入控件已经绑定另一项业务数据；未覆盖")
        return kind,key

    def observe(self,receipt,ref,kind,key):
        if kind=='lookup':
            self.lookups.add(ref['source'])
            return
        self.slots[key]=Slot(receipt,ref,self.values.resolve(ref))

    def unbound(self,declared,consumed):
        # Only identical aliases of a consumed authorized value are redundant.
        # A unique required value is never silently dropped.
        used=[self.values.values[n] for n in consumed if n in self.values.values]
        return {n for n in declared-consumed if not any(self.values.values.get(n)==v for v in used)}

    async def verify(self,browser):
        from .input_compat import verify_final_bound_field, reobserve_field
        for slot in self.slots.values():
            expected=self.values.resolve(slot.ref)
            receipt=slot.receipt
            try:
                okay=isinstance(expected,str) and await verify_final_bound_field(receipt,expected)
                if not okay:
                    # Reobserving only the same unique logical control is
                    # permitted. Never treat its absence as satisfaction.
                    fresh=await reobserve_field(browser,receipt)
                    if fresh is not None:
                        okay=await verify_final_bound_field(fresh,expected)
                        slot.receipt=fresh
            except Exception:
                okay=False
            if not okay:
                label=getattr(receipt,'label','') or slot.ref['source']
                return {"code":"BUSINESS_FIELD_UNVERIFIED","field":label,"binding":slot.ref,
                        "message":"最终业务字段「"+label+"」未能核验（当前值错误、控件已替换或选择组件未完整提交）。请仅修复该业务字段；临时搜索框不参与本轮提交校验。"}
        return None
