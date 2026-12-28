"""Boundary checks for local browser operations. See scripts/verify-browser-crew.py for native execution."""
import io
import zipfile

import pytest
from pypdf import PdfWriter

from app.browser_runner.crew_actions import choose_link, fields, consume
from app.browser_runner.crew_files import validate_report, save_report

PAGE="https://reports.example.org/weekly"
BASE=dict(device="desktop",owner="employee",tenant="organization",sessions=[],url=PAGE)


def link(path):
    return {"url":"https://reports.example.org/"+path,"label":"report"}


def test_download_must_match_one_named_link_on_this_origin():
    cmd=dict(BASE,task="下载 weekly.xlsx")
    valid=link("files/weekly.xlsx")
    assert choose_link(cmd,[link("private.xlsx"), valid])==(valid["url"],"xlsx")
    with pytest.raises(ValueError):
        choose_link(dict(cmd,task="不要下载 weekly.xlsx"),[valid])
    for other in [
        [link("private.xlsx")],
        [link("report.xlsm")],
        [link("one/weekly.xlsx"),link("two/weekly.xlsx")],
        [link("delete/weekly.xlsx")],
        [link("files/weekly.xlsx?token=1")],
        [dict(valid,url="https://example.org/weekly.xlsx")],
    ]:
        with pytest.raises(ValueError):
            choose_link(cmd,other)


def test_form_rejects_ambiguous_fields_secrets_or_unrequested_submit():
    form=dict(submit="提交",summary="周报",rows=[dict(label="标题",name="title",value="")])
    cmd=dict(BASE,tool="BROWSER_SUBMIT",task="提交表单\n标题：一月进展")
    assert fields(cmd,form)=={"title":"一月进展"}
    for change in ["只填不提交表单\n标题：一月","填写\n标题：一月","提交表单\n标题：一月\n标题：二月",
                   "提交表单\n标题：支付","提交表单\n标题：13888888888","提交表单\n标题：https://example.org"]:
        with pytest.raises(ValueError):
            fields(dict(cmd,task=change),form)
    for name in ["token","password","employeeAccount","phone"]:
        with pytest.raises(ValueError):
            fields(cmd,dict(form,rows=[dict(label="标题",name=name,value="")]))


def test_marker_persisted_and_scoped_by_tool(tmp_path,monkeypatch):
    monkeypatch.setenv("BROWSER_AGENT_DATA_DIR",str(tmp_path))
    command=dict(BASE,operationId="work",tool="BROWSER_SUBMIT")
    consume(command)
    consume(dict(command,tool="BROWSER_DOWNLOAD"))
    with pytest.raises(FileExistsError):
        consume(command)
    assert all(b"employee" not in p.read_bytes() for p in tmp_path.iterdir())


@pytest.mark.parametrize("payload",[b"name,value\nrow,=1+2",b"a,b\n1,  @sum",b"label,access token\nrow,1",
                                    b"header\n<row>\n\x00", b"<!doctype html><title>test</title>",b"x"*2100000])
def test_active_or_sensitive_csv_rejected(payload):
    with pytest.raises(ValueError):
        validate_report("csv",payload)


def test_active_pdf_or_spreadsheet_rejected():
    writer=PdfWriter()
    writer.add_blank_page(200,200)
    writer.add_js("app.alert('test')")
    stream=io.BytesIO()
    writer.write(stream)
    with pytest.raises(ValueError):
        validate_report("pdf",stream.getvalue())
    for path,xml in [("xl/vbaProject.bin",b"macro"),("xl/worksheets/sheet1.xml",b"<sheet><f>1+1</f></sheet>"),
                     ("xl/_rels/workbook.xml.rels",b'<Relationships><Relationship TargetMode="External"/></Relationships>')]:
        raw=io.BytesIO()
        with zipfile.ZipFile(raw,"w") as z:
            z.writestr(path,xml)
        with pytest.raises(ValueError):
            validate_report("xlsx",raw.getvalue())


def test_report_excerpt_and_local_name_are_bounded(tmp_path,monkeypatch):
    monkeypatch.setenv("HOME",str(tmp_path))
    monkeypatch.setenv("USERPROFILE",str(tmp_path))
    data,text=validate_report("csv",("month,count\n"+"Jan,-280\n"*700).encode())
    message=save_report("csv",data,text)
    assert len(message)<3000 and "仅为部分摘录" in message
    assert len(list((tmp_path/"Downloads/Databuddy").glob("report-*.csv")))==1
    assert save_report("csv",data,text)==message
