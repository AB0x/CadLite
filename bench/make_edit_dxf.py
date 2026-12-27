"""Generates a small drawing with every entity type CadPro can edit. Usage: make_edit_dxf.py out.dxf"""
import ezdxf, math, sys
from ezdxf.math import Vec2
from ezdxf.render import mleader
doc=ezdxf.new('R2018',setup=True); doc.header['$INSUNITS']=6
m=doc.modelspace(); doc.layers.add('L1',color=3); doc.layers.add('L2',color=5)
O=(500000,2700000)   # large coordinates, like UTM
def P(x,y): return (O[0]+x,O[1]+y)
N={'extrusion':(0,0,-1)}
def Q(x,y): return (-(O[0]+x),O[1]+y)
m.add_line(P(0,0),P(3,1),dxfattribs={'layer':'L1'})
m.add_circle(P(5,1),1.2); m.add_circle(Q(8,1),.7,dxfattribs=N)
m.add_arc(P(11,1),1,20,130); m.add_arc(Q(14,1),1,20,130,dxfattribs=N)
m.add_ellipse(P(17,1),(1.5,.5,0),.4,0.3,4); m.add_ellipse(P(21,1),(1.5,.5,0),.4)
m.add_lwpolyline([(*P(0,5),0,0,.5),(*P(2,5),0,0,-.3),(*P(2,7),.1,.2,0),(*P(0,7),0,0,.2)],close=True)
m.add_lwpolyline([(*Q(4,5),0,0,.5),(*Q(6,5),0,0,0),(*Q(6,7),0,0,-1)],dxfattribs=N)
m.add_polyline2d([(*P(8,5),.4),(*P(10,5),0),(*P(10,7),-.6)],format='xyb',close=True)
m.add_polyline3d([(*P(12,5),0),(*P(13,6),2),(*P(14,5),1)])
m.add_spline([P(16,5),P(17,7),P(18,5),P(19,7)]); m.add_open_spline([P(20,5),P(21,7),P(22,5),P(23,7),P(24,6)])
m.add_solid([P(0,10),P(1,10),P(0,11),P(1,11.5)]); m.add_solid([Q(2,10),Q(3,10),Q(2,11)],dxfattribs=N)
h=m.add_hatch(color=1); h.paths.add_polyline_path([(*P(5,10),.4),(*P(7,10),0),(*P(7,12),-.3),(*P(5,12),0)],is_closed=True)
h=m.add_hatch(color=2); e=h.paths.add_edge_path(); e.add_line(P(9,10),P(11,10)); e.add_arc(P(10,10),1,0,180,ccw=True)
h=m.add_hatch(color=2); e=h.paths.add_edge_path(); e.add_arc(P(13,10),1,30,200,ccw=False); e.add_line(P(13+math.cos(math.radians(30)),10+.5),P(12.06,9.66))
h=m.add_hatch(color=4); e=h.paths.add_edge_path(); e.add_ellipse(P(16,10),(1.2,.4),.5,0,360)
h=m.add_hatch(color=4); h.set_pattern_fill('ANSI31',scale=.1); h.paths.add_polyline_path([P(19,10),P(21,10),P(21,12),P(19,12)],is_closed=True)
b=doc.blocks.new('SYM',base_point=(.1,.2)); b.add_circle((0,0),.5); b.add_line((0,0),(1,0),dxfattribs={'layer':'L2'}); b.add_text('AB',height=.2,dxfattribs={'insert':(.2,.3)}); b.add_lwpolyline([(0,0,.5),(1,1,0),(0,1,0)],format='xyb',close=True); b.add_attdef('TAG',(0,-.5),height=.2)
b2=doc.blocks.new('NEST'); b2.add_blockref('SYM',(1,1),dxfattribs={'rotation':30,'xscale':-1,'color':0}); b2.add_line((0,0),(2,0),dxfattribs={'color':0}); b2.add_arc((1,0),.4,0,90)
for i,(sx,sy,r) in enumerate([(1,1,0),(-1,1,30),(1,-1,45),(2,2,10),(-1.5,-1.5,0),(2,1,20)]):
    r_=m.add_blockref('SYM',P(i*4,15),dxfattribs={'xscale':sx,'yscale':sy,'rotation':r,'color':6,'layer':'L1'}); r_.add_attrib('TAG','V%d'%i,P(i*4,14.3),dxfattribs={'height':.25})
    m.add_blockref('NEST',P(i*4,20),dxfattribs={'xscale':sx,'yscale':sy,'rotation':r,'color':30})
m.add_blockref('SYM',Q(26,15),dxfattribs={'extrusion':(0,0,-1),'rotation':25})
m.add_blockref('SYM',P(28,15),dxfattribs={'row_count':2,'column_count':3,'row_spacing':2,'column_spacing':1.5,'rotation':10})
for i,al in enumerate(['LEFT','CENTER','RIGHT','MIDDLE_CENTER','TOP_RIGHT','MIDDLE','ALIGNED']):
    t=m.add_text('Text %d'%i,height=.4,rotation=[0,30,200,90,0,0,0][i]); a=ezdxf.enums.TextEntityAlignment[al]
    t.set_placement(P(i*4,25),P(i*4+2,25.4) if al=='ALIGNED' else None,align=a)
for i in range(9): m.add_mtext('Line one\\PSecond %d'%i,dxfattribs={'char_height':.3,'insert':P(i*3,30),'attachment_point':i+1,'rotation':i*40})
m.add_mtext('لوحة توزيع',dxfattribs={'char_height':.3,'insert':P(28,30)})
m.add_linear_dim(base=P(0,36),p1=P(0,35),p2=P(4,35)).render(); m.add_aligned_dim(P(6,35),P(9,37),distance=1).render()
for i in range(3):
    ml=m.add_multileader_mtext('Standard'); ml.set_content('LD%d\\Ptwo'%i,char_height=.3); ml.add_leader_line(mleader.ConnectionSide.left,[Vec2(P(12+i*5,35))]); ml.build(insert=Vec2(P(14+i*5,36)))
m.add_leader([P(27,35),P(28,36),P(29,36)]); m.add_point(P(30,36))
m.add_3dface([P(31,35),P(32,35),P(32,36),P(31,36.5)])
doc.layers.add('UNUSED1'); doc.layers.add('UNUSED2')
u=doc.blocks.new('NOT_USED'); u.add_blockref('NOT_USED_INNER',(0,0),dxfattribs={'layer':'UNUSED2'})
u=doc.blocks.new('NOT_USED_INNER'); [u.add_circle((i,0),1) for i in range(400)]
doc.saveas(sys.argv[1])
