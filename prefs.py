import json,time,datetime
from xml.sax.saxutils import escape
d=lambda n:(datetime.date.today()+datetime.timedelta(days=n)).isoformat()
T=[("Up, shower, breakfast",d(0)+" 00:01"),("Left with ID and pen",d(0)+" 00:02"),("Hamase Ch4 cover: pick the direction",d(1)+" 11:00"),("Hamase Ch4 cover: finish the draft",d(2)+" 11:00"),("Put the next committee's class schedule into the app",d(5)+" 18:00")]
S={"tasks":json.dumps([{"task":a,"due":b,"status":"open"} for a,b in T]),"schedule":f"{d(2)} 19:00-20:00 Busy","apiKey":"x","geminiVoice":"Kore"}
B={"wakeEnabled":True,"reviewOn":True,"plannedEnabled":True,"flag_athenaV11":True}
print("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>"+"".join(f'<string name="{k}">{escape(v)}</string>' for k,v in S.items())+"".join(f'<boolean name="{k}" value="{str(v).lower()}" />' for k,v in B.items())+'<int name="wakeHour" value="8" /><int name="wakeMin" value="30" /></map>')
