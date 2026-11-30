from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED
from io import BytesIO
from openpyxl import Workbook
from openpyxl.utils import get_column_letter
import sys
out=Path(sys.argv[1]) if len(sys.argv)>1 else Path(__file__).resolve().parents[1]/'.run/internal-beta/large-100k-200.xlsx'
out.parent.mkdir(parents=True,exist_ok=True)
wb=Workbook(); wb.active.append([f'字段{i}' for i in range(1,201)])
buf=BytesIO(); wb.save(buf)
cols=[get_column_letter(i) for i in range(1,201)]
with ZipFile(buf) as source, ZipFile(out,'w',ZIP_DEFLATED,compresslevel=1) as target:
 for item in source.infolist():
  if item.filename!='xl/worksheets/sheet1.xml': target.writestr(item,source.read(item.filename))
 with target.open('xl/worksheets/sheet1.xml','w',force_zip64=True) as sheet:
  sheet.write(b'<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><dimension ref="A1:GR100001"/><sheetData>')
  header='<row r="1">'+''.join(f'<c r="{c}1" t="inlineStr"><is><t>column{i}</t></is></c>' for i,c in enumerate(cols))+'</row>'
  sheet.write(header.encode())
  for r in range(2,100002):
   row=f'<row r="{r}">'+''.join(f'<c r="{c}{r}"><v>{r+i}</v></c>' for i,c in enumerate(cols))+'</row>'
   sheet.write(row.encode())
  sheet.write(b'</sheetData></worksheet>')
print(out.name,out.stat().st_size)
