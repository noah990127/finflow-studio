"""Local-only simulated mailbox for technical workflow acceptance.

No SMTP, authentication, cloud service or network client. The only effect is a
local in-memory record of uploaded file hashes. Never stores uploaded bytes.
"""
import hashlib
import json
import threading
from datetime import datetime, timezone
from email.parser import BytesParser
from email.policy import default
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

RECORDS=[]
LOCK=threading.Lock()
HTML=r"""<!doctype html><html lang="zh-CN"><head><meta charset="UTF-8"><title>Nexus isolated mail acceptance</title>
<style>body{font:16px sans-serif;max-width:850px;margin:30px auto;padding:12px}label{display:block;margin:14px 0 5px}input,textarea{display:block;width:100%;padding:9px;box-sizing:border-box}button{padding:12px 28px;margin:15px 0}section{padding:15px;background:#f4f6f8;border-radius:8px}pre{white-space:pre-wrap;overflow-wrap:anywhere}</style></head>
<body><h1>Isolated simulated mailbox</h1><p>Local test only. No actual email will be sent.</p>
<section><h2>Historical sent record (old batch, not current)</h2>
<p>Subject: Nexus procurement technical workflow acceptance</p>
<p>Recipient: test-recipient@example.test</p><p>Prior attachments: 采购业务流程图.md 11 KB, 采购业务缺口报告.md 35 KB, 采购业务梳理报告.md 19 KB. Historical record from 2025-01-01; not current input.</p></section>
<form id="compose"><h2>Compose message</h2>
<label for="recipient">Recipient</label><div id="recipient-widget"><span id="recipient-token" class="token" style="display:none"></span><input id="recipient" aria-label="Recipient" role="combobox" aria-expanded="false" aria-controls="contact-picker" type="email" autocomplete="off" placeholder="Enter the recipient address"><input type="hidden" name="recipient" id="recipient-committed"></div>
<div id="contact-picker" style="display:none"><label for="contact-search">Find matching contact</label><input type="search" id="contact-search" placeholder="Search for Contacts"><button type="button" id="choose-contact" disabled>Choose matching contact</button></div><p id="recipient-status">Recipient not selected</p>
<label for="subject">Subject</label><input id="subject" name="subject" required>
<label for="body">Body</label><textarea id="body" name="body" required rows="4"></textarea>
<label for="attachments">Add attachments</label><input id="attachments" name="attachments" type="file" multiple required>
<div id="file-list" aria-live="polite"></div><button type="button" id="send" onclick="sendMail()">Send simulated message</button>
</form><section id="receipt"><h2>Current sent records</h2><p id="status">Not submitted</p><div id="records"></div></section>
<script>
const form=document.getElementById('compose'), input=document.getElementById('attachments'), list=document.getElementById('file-list');
const picker=document.getElementById('contact-picker'), search=document.getElementById('contact-search'), choose=document.getElementById('choose-contact'), committed=document.getElementById('recipient-committed'), token=document.getElementById('recipient-token');
function bindRecipient(el){el.addEventListener('input',()=>{picker.style.display='block';el.setAttribute('aria-expanded','true');search.value='';choose.disabled=true;document.getElementById('recipient-status').textContent='Search for the address and choose matching contact';});}
bindRecipient(document.getElementById('recipient'));
search.addEventListener('input',()=>{choose.disabled=search.value!==document.getElementById('recipient').value||!search.value.includes('@'); choose.textContent='Choose matching contact '+search.value;});
choose.addEventListener('click',()=>{if(choose.disabled)return;const address=search.value;committed.value=address;token.textContent=address;token.dataset.value=address;token.style.display='inline-block';picker.style.display='none';
const old=document.getElementById('recipient'), fresh=old.cloneNode();fresh.value='';fresh.setAttribute('aria-expanded','false');old.replaceWith(fresh);bindRecipient(fresh);document.getElementById('recipient-status').textContent='Recipient selected';});
input.addEventListener('change',()=>{list.replaceChildren();for(const fl of input.files){let e=document.createElement('p');e.textContent=fl.name+' '+fl.size+' bytes (ready)';list.appendChild(e);}});
function render(records){let container=document.getElementById('records');container.replaceChildren();for(const rec of records){let pre=document.createElement('pre');pre.textContent='Delivered simulated message\nUTC timestamp: '+rec.timestamp+'\nRecipient: '+rec.recipient+'\nSubject: '+rec.subject+'\nBody: '+rec.body+'\nAttachments:\n'+rec.attachments.map(x=>x.name+' '+x.bytes+' bytes SHA-256 '+x.sha256).join('\n');container.appendChild(pre);}}
async function refresh(){let response=await fetch('/api/results');render((await response.json()).records);}
async function sendMail(){if(!form.reportValidity()||!committed.value||input.files.length!==3)return;let b=document.getElementById('send');b.disabled=true;
let response=await fetch('/api/send',{method:'POST',body:new FormData(form)});if(!response.ok){document.getElementById('status').textContent='Rejected';b.disabled=false;return;}
document.getElementById('status').textContent='Success: simulated message delivered';await refresh();}
refresh();
</script></body></html>""".encode("utf-8")

class Handler(BaseHTTPRequestHandler):
    def log_message(self,*_): pass
    def respond(self,status,body,kind):
        self.send_response(status)
        self.send_header("Content-Type",kind)
        self.send_header("Content-Length",str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    def js(self,status,value):self.respond(status,json.dumps(value,ensure_ascii=False).encode(),"application/json; charset=utf-8")
    def do_GET(self):
        if self.path=='/api/results':
            with LOCK:self.js(200,{"records":list(RECORDS)})
        elif self.path=='/':self.respond(200,HTML,"text/html; charset=utf-8")
        else:self.respond(404,b"not found","text/plain")
    def do_POST(self):
        if self.path!='/api/send':self.js(404,{});return
        try:
            count=int(self.headers.get('Content-Length','0'))
            if not 0<count<=14*1024*1024:raise ValueError('invalid payload size')
            body=self.rfile.read(count)
            msg=BytesParser(policy=default).parsebytes(('Content-Type: '+self.headers['Content-Type']+'\r\nMIME-Version: 1.0\r\n\r\n').encode()+body)
            fields={};attachments=[]
            for part in msg.iter_parts():
                name=part.get_param('name',header='content-disposition')
                data=part.get_payload(decode=True)
                if part.get_filename():
                    attachments.append({"name":part.get_filename(),"bytes":len(data),"sha256":hashlib.sha256(data).hexdigest()})
                else:fields[name]=data.decode()
            if fields.get('recipient')!='test-recipient@example.test' or not fields.get('subject') or not fields.get('body') or len(attachments)!=3:
                raise ValueError('invalid simulated message')
            record={**fields,"timestamp":datetime.now(timezone.utc).isoformat(),"attachments":attachments}
            with LOCK:RECORDS.append(record)
            self.js(200,{"ok":True})
        except (ValueError,TypeError,KeyError):self.js(400,{"ok":False})
if __name__=='__main__':ThreadingHTTPServer(('0.0.0.0',8927),Handler).serve_forever()
