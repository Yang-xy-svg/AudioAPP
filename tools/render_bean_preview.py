"""Render a design presentation of the implemented Compose UI (sample data).
This is a design preview, not an Android device screenshot.
"""
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont
import math

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / 'docs' / 'design'
OUT.mkdir(parents=True, exist_ok=True)
S = 2
im = Image.new('RGB', (1420*S, 1140*S), '#EAF0E6')
d = ImageDraw.Draw(im)
INK, MUTED, GREEN, PALE, BG = '#24352C', '#7A867D', '#50745E', '#E2EDDF', '#F6F8F3'
FONT = 'C:/Windows/Fonts/msyh.ttc'
BOLD = 'C:/Windows/Fonts/msyhbd.ttc'
def text(x,y,t,size=14,c=INK,bold=False):
    d.text((int(x*S),int(y*S)),t,font=ImageFont.truetype(BOLD if bold else FONT,int(size*S)),fill=c)
def box(x,y,w,h,color='white',r=24,outline=None):
    d.rounded_rectangle((x*S,y*S,(x+w)*S,(y+h)*S),radius=r*S,fill=color,outline=outline,width=S)
def line(points,color=GREEN,width=2):
    d.line([(int(x*S),int(y*S)) for x,y in points],fill=color,width=max(1,int(width*S)),joint='curve')
def ellipse(x,y,w,h,color):
    d.ellipse((x*S,y*S,(x+w)*S,(y+h)*S),fill=color)
def curve(coords):
    pts=[]
    for a,b,c,e in coords:
        for i in range(31):
            t=i/30; u=1-t
            pts.append((u**3*a[0]+3*u*u*t*b[0]+3*u*t*t*c[0]+t**3*e[0], u**3*a[1]+3*u*u*t*b[1]+3*u*t*t*c[1]+t**3*e[1]))
    return pts
def bean(x,y,size):
    k=size/108
    tr=lambda p:(x+p[0]*k,y+p[1]*k)
    shape=curve([((62,24),(80,27),(86,45),(77,59)),((77,59),(72,67),(63,67),(61,77)),((61,77),(58,89),(39,87),(30,76)),((30,76),(17,60),(23,40),(37,31)),((37,31),(45,25),(52,22),(62,24))])
    d.polygon([(int(tr(p)[0]*S),int(tr(p)[1]*S)) for p in shape],fill='#73967B')
    seam=curve([((61,34),(40,40),(66,63),(44,76))])
    line([tr(p) for p in seam],BG,4*k)
    for center,span in [(14,10),(7,15),(93,10),(100,15)]:
        direction=-1 if center<54 else 1
        pts=[tr((center+direction*5*math.sin(math.pi*i/30),54-span+span*2*i/30)) for i in range(31)]
        line(pts,GREEN,3*k)
def icon(x,y,kind,color=GREEN,size=24):
    k=size/24
    def ln(ps): line([(x+a*k,y+b*k) for a,b in ps],color,1.7*k)
    if kind==0:
        box(x+8*k,y+2*k,8*k,12*k,color,4*k)
        ln([(5,10),(5,14),(7,18),(12,20),(17,18),(19,14),(19,10)])
        ln([(12,20),(12,24)]); ln([(8,24),(16,24)])
    elif kind==1:
        ln([(2,7),(10,7),(13,10),(22,10),(22,21),(2,21),(2,4),(10,4),(13,7)])
        ln([(7,14),(17,14)]);ln([(7,18),(14,18)])
    else:
        ln([(12,1),(12,23),(19,17),(6,6),(12,1),(19,7),(6,19)])
def button(x,y,w,label,tonal=False):
    box(x,y,w,46,PALE if tonal else GREEN,24)
    f=ImageFont.truetype(FONT,14*S); tw=d.textlength(label,font=f)/S
    text(x+(w-tw)/2,y+12,label,14,GREEN if tonal else 'white')

bean(58,30,70)
text(142,38,'录音豆',32,bold=True)
text(143,85,'三页，刚刚好。让记录回到简单。',17,MUTED)
text(1070,64,'UI DESIGN  /  01',14,GREEN)

def phone(x,page,title,sub):
    y=168; w=390; h=856
    box(x-4,y-4,w+8,h+8,'#D8E1D4',40)
    box(x,y,w,h,BG,36)
    text(x+24,y+16,'9:41',12,bold=True)
    text(x+306,y+17,'•••  ▰',12)
    bean(x+20,y+43,34);text(x+62,y+49,'录音豆',16,bold=True)
    text(x+277,y+53,'● 设备在线',11,MUTED)
    text(x+22,y+106,title,27,bold=True)
    text(x+22,y+149,sub,12,MUTED)
    ny=y+h-78
    box(x,ny,w,78,'white',24)
    for i,label in enumerate(['录音','文件','连接']):
        nx=x+64+i*130
        if i==page: box(nx-25,ny+10,50,29,PALE,16)
        icon(nx-10,ny+13,i,GREEN if i==page else MUTED,21)
        text(nx-13,ny+45,label,12,GREEN if i==page else MUTED,bold=i==page)
    return y

x=65;y=phone(x,0,'把声音，留下来','一颗小豆子，收好每一个值得记住的瞬间。')
box(x+22,y+190,346,150,PALE,28)
text(x+45,y+212,'录音豆电量',13,GREEN)
text(x+43,y+237,'88',48);text(x+112,y+271,'%',19)
text(x+45,y+307,'3.98 V · 电量为估算值',11,GREEN)
bean(x+254,y+218,90)
box(x+22,y+362,346,289,'white',30)
text(x+117,y+387,'准备好，听见生活',15,bold=True)
text(x+87,y+423,'00:00:00',34)
ellipse(x+133,y+480,124,124,'#F0F5EC');ellipse(x+145,y+492,100,100,GREEN)
icon(x+180,y+524,0,'white',30)
text(x+123,y+620,'轻点一下，开始录音',13,MUTED)
for xx,label,val in [(x+22,'SD 卡','已就绪'),(x+201,'录音状态','待机')]:
    box(xx,y+673,167,77,'white',22);text(xx+18,y+687,label,11,MUTED);text(xx+18,y+711,val,16,bold=True)

x=515;y=phone(x,1,'声音收藏夹','录下的每一刻，都在这里。')
text(x+23,y+200,'SD 卡录音 · 3 条',12,MUTED);button(x+252,y+184,115,'刷新列表',True)
for i,(title,meta,local) in enumerate([('2026年10月31日 10:30','第 12 段  ·  8.4 MB',True),('2026年10月31日 09:15','第 11 段  ·  21.6 MB',False),('2026年10月30日 18:42','第 10 段  ·  12.8 MB',False)]):
    yy=y+250+i*151
    box(x+22,yy,346,135,'white',22);text(x+39,yy+18,title,16,bold=True);text(x+39,yy+47,meta+('  ·  已保存' if local else ''),11,MUTED)
    line([(x+39,yy+76),(x+351,yy+76)],'#E2E8DE',1)
    button(x+39,yy+86,201,'播放' if local else '下载并播放',local)
    text(x+267,yy+99,'删除' if local else '仅下载',12,GREEN)
text(x+23,y+721,'下载后的录音可离线播放',12,MUTED)

x=965;y=phone(x,2,'和豆子连上线','蓝牙负责控制，WiFi 热点负责传输。')
box(x+22,y+190,346,182,'white',26)
ellipse(x+43,y+211,42,42,PALE);text(x+53,y+219,'01',14,GREEN,bold=True)
text(x+98,y+220,'蓝牙连接',20,bold=True);text(x+43,y+270,'录音豆 · 已连接',13,MUTED);button(x+43,y+307,304,'断开蓝牙')
box(x+22,y+394,346,294,'white',26)
ellipse(x+43,y+415,42,42,PALE);text(x+53,y+423,'02',14,GREEN,bold=True)
text(x+98,y+424,'WiFi 直连',20,bold=True)
text(x+43,y+475,'热点已开启 · 192.168.4.1',13,MUTED)
button(x+43,y+511,304,'关闭热点')
box(x+43,y+569,304,46,'white',24,'#A7B4A8');text(x+124,y+582,'打开手机 WiFi 设置',14,GREEN)
text(x+43,y+634,'选择 OpenMic-xxxx（无密码），',11,MUTED)
text(x+43,y+654,'保持连接后，到文件页查看录音。',11,MUTED)
text(x+110,y+721,'手动地址与设备发现',13,GREEN)

text(66,1066,'录音控制',17,bold=True);text(516,1066,'SD 卡文件',17,bold=True);text(966,1066,'设备连接',17,bold=True)
text(66,1103,'设计预览 · 电量与录音文件为示例数据，实际 APP 显示设备上报的数据。',13,MUTED)
im.resize((1420,1140),Image.Resampling.LANCZOS).save(OUT/'bean-app-preview.png')

# The standalone mark uses the same geometry and palette as the Android vector.
im=Image.new('RGB',(512*S,512*S),'#F0F5E9');d=ImageDraw.Draw(im)
bean(56,56,400)
im.resize((512,512),Image.Resampling.LANCZOS).save(OUT/'bean-icon-preview.png')
print(OUT/'bean-app-preview.png')
