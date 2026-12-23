// Rebuild the original pixel art for both loaders with node tools/business_art.cjs
const fs=require("node:fs"), path=require("node:path"), z=require("node:zlib")
const roots=["forge-1.20.1","neoforge-1.21.1"].map(v=>path.join(__dirname,"..",v,"src/main/resources/assets/maid_restaurant_business"))
function emit(file,data){if(process.argv.includes("--roster-only") && !file.includes("/schedule_board."))return;if(process.argv.includes("--models-only") && file.startsWith("textures/gui/"))return;for(const root of roots)fs.writeFileSync(path.join(root,file),data)}
function u32(v){const b=Buffer.alloc(4);b.writeUInt32BE(v>>>0);return b}
function chunk(key,b){const data=Buffer.concat([Buffer.from(key),b]);let c=-1;for(const byte of data){c^=byte;for(let i=0;i<8;i++)c=(c>>>1)^((c&1)?0xedb88320:0)}
return Buffer.concat([u32(b.length),data,u32(~c)])}
let W,H,img,seed=715
const rand=()=>((seed=1664525*seed+1013904223>>>0)/4294967296)
function start(w,h){W=w;H=h;img=Buffer.alloc((W*4+1)*H)}
function png(file){emit("textures/"+file+".png",Buffer.concat([Buffer.from("89504e470d0a1a0a","hex"),chunk("IHDR",Buffer.concat([u32(W),u32(H),Buffer.from([8,6,0,0,0])])),chunk("IDAT",z.deflateSync(img,{level:9})),chunk("IEND",Buffer.alloc(0))]))}
function px(x,y,col,d=0){if(x<0||y<0||x>=W||y>=H) throw Error([x,y])
let i=y*(4*W+1)+1+x*4,v=parseInt(col,16)
for(let s of [16,8,0])img[i++]=Math.max(0,Math.min(255,((v>>s)&255)+d));img[i]=255}
function rect(x,y,w,h,c,noise=0,round=0){for(let j=0;j<h;j++){let cut=Math.max(0,round-Math.min(j,h-1-j));for(let i=cut;i<w-cut;i++)px(i+x,y+j,c,noise?Math.round((rand()-.5)*noise):0)}}
const ink="41262a",wood="8c4b35",edge="633228",honey="ffc968",gold="c47b38",white="fff8d9",paper="f7e4ba",tea="265358",jade="488880",rose="bd443b"
function line(x,y,w,c){rect(x,y,w,1,c)}
function slab(x,y,w,h,r,base,hi,lo,border=ink){
rect(x,y,w,h,border,0,r);rect(x+1,y+1,w-2,h-2,lo,3,Math.max(0,r-1))
rect(x+1,y+1,w-3,h-4,hi,3,Math.max(0,r-1));rect(x+2,y+2,w-5,h-6,base,6,Math.max(0,r-2))}
function tack(x,y){rect(x,y,5,5,edge,0,1);rect(x,y,4,4,gold,0,1);rect(x+1,y+1,2,2,honey);px(x+1,y+1,white)}
function sprite(x,y,rows,pal={}){let p={k:ink,g:gold,y:honey,w:white,b:wood,r:rose,t:tea,j:jade,p:paper,x:"6b8591",s:"aac7bf",a:"f49148",d:"823c31",...pal}
rows.forEach((row,v)=>[...row].forEach((q,u)=>{if(p[q])px(x+u,y+v,p[q])}))}
const clock=["....kkkkkk....","..kkgyyyygkk..",".kgygwwwwgygk.",".kywwwwwwwwyk.","kgywwwwkwwwygk","kywwwwwkwwwwyk","kywwwwwkwwwwyk","kywwkkkrwwwwyk","kgwwwwwwwwwwgk","kgpwwwwwwwwpgk",".kgppwwwwppgk.",".kgggppppgggk.","..kkggggggkk..","....kkkkkk...."]
const fox=[".kk..........kk.",".kak........kak.",".kyrkkkkkkkkrak.",".kyrryyyyyyarrk.",".karyyaaayyaark.",".kaaaaaaaaaaaak.","kraagkaaaakgaark","krwwkkaaaakkwwrk","kwwwkkawwakkwwwk",".kwwwpwwwwpwwwk.","..kpwwwkkwwwpk..","....kppwwppk....","...krkkkkkkrk...","..krrrkggkrrrk..","..kk..kyyk..kk..",".......kk......."]
function frame(bg,delivery){
start(272,218)
slab(0,0,272,218,5,wood,"cd8551",edge,"2c2027")
for(let j=0;j<74;j++){let y=3+Math.floor(210*rand()),x=4+Math.floor(231*rand());line(x,y,2+Math.floor(27*rand()),rand()<.48?"9f5936":"743d31")}
slab(5,5,262,207,3,paper,honey,"b7733a",ink)
rect(8,8,255,200,paper,9,1)
rect(8,8,255,22,bg,7,1);line(8,30,255,edge);line(8,31,255,honey)
for(let x of [9,258])for(let y of [9,202])tack(x,y)
if(delivery)sprite(17,10,fox);else sprite(18,11,clock)
for(let i=0;i<2;i++){let x=108+i*46;rect(x,2,10,7,ink,0,1);rect(x+1,2,8,6,gold,0,1);rect(x+2,2,5,5,honey);line(x+2,3,5,white)}
}
frame(tea,false)
for(let y of [58,84,181]){line(14,y,242,"c59666");line(14,y+1,242,white)}
for(let i=0;i<8;i++){let x=14+i%2*124,y=88+Math.floor(i/2)*23
rect(x,y,119,21,"d7aa77",0,2);rect(x,y,119,20,"fff2d0",6,2)
rect(x+2,y+2,17,16,"efd6a4",4,2)}
rect(15,185,144,19,"ecd19f",5,2)
png("gui/schedule_board_bg")
frame("803530",true)
rect(13,35,245,15,"e4c393",4,2)
for(let i=0;i<5;i++){
let y=52+25*i
rect(13,y,245,24,i%2===0?"ffefcc":"f8e1b6",6,1)
slab(29,y+1,22,22,2,"d8ad7b","aa6b48","fff9da","c68c55")
rect(56,y+9,86,6,"bd875f",0,1);rect(57,y+10,84,4,"80533e")
for(let x of [149,196])rect(x,y+4,1,16,"d5af81")
line(14,y+23,243,"d9b281")}
slab(13,180,245,24,2,"743b32","9d5841","502b2b")
rect(136,184,1,15,"c5925e")
png("gui/jiuhu_station_gui")
// Hand drawn control glyphs, 16 pixels per cell.
start(256,64)
const icons=[
["..kkkkkkkkk...",".kwwwwwwwwwk..",".kwrrrwwrrwk..",".kwwwwwwwwwk..",".kwbbbbbbwwk..",".kwwwwwwwwwk..",".kwbbbwwkwkk..",".kwwwwwkjkkjk.",".kwbbwwkjjjk..",".kpwwkkjjjk...",".kpwwkjjjk....",".kkkkkkyk.....",".............."],
["......kk......",".....kyyk.....","....kkkkkk....","...kgyyyygk...","..kgywwyyygk..","..kywyyyyygk..","..kyyyyyyygk..","..kgayyyaggk..",".kgyyyyyyyggk.","kgyyyyyyyyyggk",".kkkkkkkkkkkk.",".....kggk.....","......kk......"],
["...k..k..k....","..kw.kw.kw....","...w..w..w....","....kkkkkk....","..kkxxxxxxkk..","kkwwwwwwwwwwkk","kxxssssssssxxk",".ktjjjjjjjjtk.","..ktjjjjjjtk..","..kttttttttk..","...kkkkkkkk...","...krkrrkrk...","...kkkykkkk..."],
[".....kkkk.....","...kkggggkk...","..kyyyyyyyyk..",".kyywwyyyayyk.",".kyaaaaaaaagk.",".kkkkkkkkkkkk.","kggggggggggggk","kwppppppppppwk",".kkkkkkkkkkkk.","..kssssssssk..","...kxxxxxxk...","....kkkkkk...."],
["......kk......",".....kyyk.....","......kk......","....kksskk....","...kswwwssk...","..kswwwwsssk..",".kswwwwwssss k".replace(' ',''),".kswwwwsssxk..",".kssssssxxxk..","kwwwwwwwwwwwk.","kgggggggggggk.","..kkkkkkkkk..."],
[".....kkkk.....","....kyyggk....","..kkkggggkkk..",".kyyyggyyyygk.",".kyyyrryyyygk.",".kggggggggggk.",".kgyyrryygggk.",".kgyyrryygggk.",".kgyyrryygggk.",".kgggrrgggggk.",".kkkkkkkkkkkk."],
["..kkkkkkkkkk..",".kwwwwwwwwwsk.",".kksssssssskk.","..kkkkkkkkkk..",".kwwwwwwwwwsk.",".kksssssssskk.","..kkkkkkkkkk..",".kwwwwwwwwwsk.",".kksssssssskk.","...kxxxxxxk...","....kkkkkk...."],
[".........kjk..","...kk....kwk..","..kswk..kkk...",".kswwsk.kwsk..",".kwwwsk..kk...",".kksskk.......","...kk..k......",".kkkkkkwk kkk..".replace(' ',''),".kwwwwwwwwwsk.",".ktjjjjjjjtk..","..ktjjjjjtk...","...kkkkkkk...."]]
icons.forEach((ic,i)=>sprite(i*16+1,1,ic))
sprite(129,1,clock);sprite(145,0,fox)
sprite(162,2,["...kkkk....","..kgwwgk...","..kg..gk...","..kg..gk...",".kkkkkkkk..","kgyyyyyygk.","kgyykkkygk.","kgyyykyygk.","kggggggggk.",".kkkkkkkk.."])
sprite(177,2,[".kkkkkkkkkkk..","krrkpwwwwwwrk.","krgkpwwbbbbbk.","krgkpwwwwwwrk.","krgkpwbbbbwrk.","krgkpwwwwwwrk.","krgkpwbbwwwrk.","krgkpwwwwwwrk.","krrkkpwwwwprk.",".kkkkkkkkkkk.."])
for(let i=0;i<3;i++){
let x=i*24
slab(x,18,23,13,3,["b48664","42977a","ae9d8d"][i],["d6b38c","94d9a6","d5c4a8"][i],["83533c","256150","918377"][i],"67432f")
slab(x+(i===1?12:1),19,10,11,2,i===2?"c2b59e":"fff3cf",white,"cc9556","815630")
if(i===1)sprite(x+3,21,[".....w","....ww","w..ww.","wwww..",".ww..."])
else line(x+13,24,6,"f8d9ac")}
png("gui/business_controls")

// Both wall models use flush, non-overlapping parts. Dimensions in
// sixteenths of a block. The front is north, so x runs right to left in JSON.
function wallParts(uv){
  const parts=[]
  function part(name,x,y,z,width,height,depth,base,paint={}){
    const faces={}
    for(const f of ["north","east","south","west","up","down"]){
      const id=paint[f] || base
      if(!uv[id])throw Error("Missing material: "+name+" "+id)
      faces[f]={uv:uv[id],texture:"#atlas"}
    }
    parts.push({name,from:[16-x-width,y,z],to:[16-x,y+height,z+depth],faces})
  }
  function geometry(){
    const elements=JSON.parse(JSON.stringify(parts))
    const axes=[["west","east"],["down","up"],["north","south"]]
    for(const a of elements)for(const b of elements){
      if(a===b)continue
      const gap=axes.map((_,i)=>Math.min(a.to[i],b.to[i])-Math.max(a.from[i],b.from[i]))
      if(gap.every(v=>v>0))throw Error("Overlapping parts: "+a.name+" and "+b.name)
      axes.forEach(([low,high],i)=>{
        if(gap.some((v,j)=>i!==j && v<=0))return
        if(a.from[i]===b.from[i] || a.to[i]===b.to[i])
          throw Error("Coincident faces: "+a.name+" and "+b.name)
        // Remove flush, fully covered faces. Partial contacts face in opposite directions.
        if(!axes.every((_,j)=>i===j || (a.from[j]>=b.from[j] && a.to[j]<=b.to[j])))return
        if(a.from[i]===b.to[i])delete a.faces[low]
        if(a.to[i]===b.from[i])delete a.faces[high]
      })
    }
    return elements
  }
  return {part,parts,geometry}
}
function ticketRail() {
  const atlas = "ticket_rail"
  const colors = {
    chalk:"ffffff", milk:"f2f2f2", shell:"dfdfdf", edge:"b0abbc",
    steel:"938eac", dark:"68657e", rubber:"3f3f4d", slot:"333341",
    slip:"f2efdc", side:"d6cdb9", print:"64616a"
  }
  const uv = {}
  start(128,128)
  rect(0,0,128,128,colors.edge)
  const tile=(name,x,y,w,h)=>{uv[name]=[x,y,x+w,y+h].map(v=>v/8)}
  // Leave a generous bleed around each solid colour to avoid stray edge pixels.
  Object.entries(colors).forEach(([id,col],i)=>{
    const x=(i%8)*16, y=80+16*Math.floor(i/8)
    rect(x,y,16,16,col)
    tile(id,x+4,y+4,8,8)
  })
  const C=colors
  // Thermal ticket. Cream stock, item quantities, dotted rule and barcode.
  tile("ticket",8,8,26,32)
  rect(0,0,44,48,C.slip)
  line(8,8,26,"ccc4b7")
  line(8,9,26,"e0dacb")
  rect(8,10,1,30,"fffdec")
  rect(33,10,1,30,"e2dacc")
  sprite(11,12,[".k.k.","kkkkk",".k.k.","kkkkk",".k.k."],{k:C.print})
  line(18,12,10,C.print)
  line(18,13,10,C.print)
  line(18,15,7,"9a928b")
  for(let y of [18,31])for(let x=11;x<31;x+=3)line(x,y,2,"b4aa9c")
  for(let i=0;i<3;i++){
    const y=20+4*i
    rect(11,y,2,2,C.steel)
    line(15,y,[8,11,6][i],C.print)
    line(15,y+1,[5,7,8][i],"c7bdac")
    line(28,y,3,C.print)
  }
  for(let x of [12,14,15,17,20,21,22,24,26,27,29])rect(x,33,1,4,C.print)
  tile("grip",56,8,14,8)
  rect(52,4,22,16,C.edge)
  rect(56,8,14,7,C.shell)
  line(56,8,14,C.chalk)
  rect(58,10,10,3,C.steel)
  rect(58,10,10,2,C.dark)
  rect(59,11,8,1,C.rubber)
  for(const [i,on] of [false,true].entries()){
    let y=28+16*i
    tile(on?"active":"idle",56,y,48,7)
    rect(52,y-4,56,15,C.shell)
    line(56,y,48,C.chalk)
    rect(56,y+1,48,4,C.milk)
    line(56,y+6,48,C.edge)
    for(let x of [59,61,63])rect(x,y+2,1,2,C.steel)
    rect(96,y+2,5,2,C.dark)
    line(97,y+2,3,on?"a7eab0":C.edge)
    line(97,y+3,3,on?"65bc86":C.steel)
  }
  png("block/"+atlas)
  const {part,parts,geometry}=wallParts(uv)
  function save(id,scale,offset){
    const elements=geometry()
    const texture="maid_restaurant_business:block/"+atlas
    const model={parent:"minecraft:block/block",textures:{atlas:texture,particle:texture},
      display:{gui:{rotation:[8,167,0],translation:[-1,offset,0],scale:[scale,scale,scale]},
        fixed:{rotation:[0,180,0],translation:[0,offset,7],scale:[1,1,1]}},elements}
    emit("models/block/"+id+".json",JSON.stringify(model,null,2)+"\n")
  }
  // The end caps own the entire side silhouette. Nothing projects through them.
  part("wall bracket",1,10,15.375,14,3.5,.625,"steel",{down:"dark"})
  for(const x of [1,14])
    part("end cap",x,10,14.5,1,3.5,.875,"dark",{up:"steel",north:"steel",down:"rubber"})
  part("aluminium housing",2,11.75,14.5,12,1.75,.875,"edge",{up:"shell",north:"idle"})
  part("recessed slot",2,10.5,15.125,12,1.25,.25,"slot")
  part("lower lip",2,10,14.75,12,.5,.625,"steel",{north:"edge",up:"dark",down:"dark"})
  part("spring anchor",6.25,11.375,14.5,3.5,.375,.625,"rubber")
  part("back jaw",6.25,10.5,14.625,3.5,.875,.5,"rubber")
  part("spring mount",6,10.75,14.25,4,2.25,.25,"rubber",{up:"dark"})
  part("lever",6.25,11,14,3.5,2,.25,"steel",{north:"grip",up:"milk"})
  save("order_clip",1.02,-3.76)
  parts.find(p=>p.name==="aluminium housing").faces.north.uv=uv.active
  part("ticket",4.75,2.75,14.5,6.5,8.625,.125,"side",{north:"ticket",south:"slip"})
  for(let i=0;i<6;i++)part("tear",5+i,2.5,14.5,.75,.25,.125,"side",{north:"slip"})
  save("order_clip_filled",1.02,0)
}
ticketRail()

// Wooden weekly roster. Tile positions are pixels in a 128x128 atlas.
// In the models, one unit = eight texels, or one sixteenth of a block.
function scheduleBoard(){
  seed=809
  start(128,128)
  const atlas="schedule_board",uv={}
  const tile=(name,x,y,w,h)=>{uv[name]=[x,y,x+w,y+h].map(n=>n/8)}
  const brown="4b2a22", cream="fff0cc", rule="d4af7d"
  rect(0,0,128,128,"683926")

  // A warm paper pad with the three staff members and their duty blocks.
  tile("roster",2,2,84,40)
  rect(0,0,88,44,"ebcc97")
  rect(2,2,84,40,"f9e5b7",5)
  line(2,2,84,"fff6d7")
  line(2,41,84,"dfbc86")
  rect(4,6,80,34,rule)
  rect(4,6,80,7,"e9c795")
  rect(65,6,19,7,"eab499")
  const letters={
    M:[17,27,21,17,17],T:[31,4,4,4,4],W:[17,17,21,21,10],
    F:[31,16,30,16,16],S:[15,16,14,1,30],
    C:[15,16,16,16,15],H:[17,17,31,17,17],E:[31,16,30,16,31],
    D:[30,17,17,17,30],U:[17,17,17,17,14],L:[16,16,16,16,31]
  }
  function letter(x,y,c,col){
    letters[c].forEach((bits,j)=>{
      for(let i=0;i<5;i++)if(bits&(16>>i))px(x+i,y+j,col)
    })
  }
  for(let d=0;d<7;d++)letter(22+d*9,7,"MTWTFSS"[d],d<5?"774933":"aa473c")
  // Ribbon at the head of the staff column.
  sprite(8,7,["rr.....rr","rprr.rrpr","rppprpppr","rprr.rrpr","rr.....rr"],{r:"b64455",p:"f78384"})
  const shifts=[
    ["6f4934","ac7042","629586","8bbca0",[[0,3],[5,2]]],
    ["453038","76576a","c36146","f1906c",[[2,3]]],
    ["8c532c","e7a342","646598","969ad2",[[0,2],[4,2]]]
  ]
  for(let row=0;row<3;row++){
    const [hair,light,shadow,accent,blocks]=shifts[row],y=13+row*9
    rect(5,y,78,8,row===1?"f9e4bd":cream)
    for(let i=0;i<7;i++)rect(19+i*9,y,1,8,rule)
    sprite(6,y,["..hwwwh..",".hwlllwh.","hlllhlhhh","hhhfhffhh","hhfkfkfhh","hhpfffphh",".hfffffh.","..hrwrh.."],
      {h:hair,l:light,w:"ffffff",f:"ffcf96",k:"472a28",p:"f79475",r:shadow})
    rect(16,y+2,2,4,shadow)
    for(let [day,count] of blocks){
      const x=20+9*day, width=9*count-1
      rect(x,y+1,width,6,shadow,0,1)
      rect(x+1,y+1,width-2,4,accent)
      line(x+2,y+2,2,"fff4c9")
    }
  }

  // Long rails with end grain, routed highlights and staggered grooves.
  function oak(name,x,y,w,h,vertical=false){
    const bands=["602e20","d99856","ac6234","97502c","88432a","7d3d24","632d20","49271f"]
    const put=(u,v,col)=>vertical?px(x+v,y+u,col):px(x+u,y+v,col)
    tile(name,x,y,vertical?h:w,vertical?w:h)
    for(let j=0;j<h;j++){
      for(let i=0;i<w;){
        const len=3+Math.floor(rand()*17), c=bands[j]
        const shift=rand()<.5 ? -10 : 10
        for(let k=0;k<len&&i<w;k++,i++){
          if(vertical)px(x+j,y+i,c,shift)
          else px(x+i,y+j,c,shift)
        }
      }
    }
    for(let i=6;i<w-3;i+=24)for(let j=0;j<4;j++)put(i+j,3,"b86e3a")
  }
  oak("crown",4,48,112,8)
  oak("sill",4,60,112,6)
  oak("post",92,2,42,6,true)
  oak("side",103,2,42,8,true)
  oak("grain",4,70,112,8)

  // Carved wood sign with cream lettering and two brass rivets.
  tile("plaque",4,82,60,9)
  rect(4,82,60,9,"45201d")
  rect(4,82,60,8,"96512d")
  line(4,82,60,"da9650")
  rect(5,83,58,7,"593023")
  for(let i=0;i<8;i++)letter(10+i*6,84,"SCHEDULE"[i],"ffdb96")
  for(let x of [6,60]){
    rect(x,85,2,3,"a56131")
    rect(x,85,2,2,"e6ad59")
    px(x,85,"fff4ad")
  }

  tile("hinge",72,82,6,4)
  for(let i=0;i<4;i++)line(72,82+i,6,["ffe6a3","b86c30","ffd277","8f4b28"][i])
  tile("pin",83,83,4,4)
  rect(83,83,4,4,"5b3021")
  rect(84,84,2,2,"d89751")
  px(84,84,"ffdf8c")
  tile("pencil",116,2,5,28)
  for(const [i,c] of ["9c392e","ff9070","e55443","d24433","872d27"].entries())rect(116+i,2,1,28,c)
  rect(116,2,5,3,"ffaba0")
  for(let i=0;i<3;i++)line(116,5+i,5,["864c26","f8c36a","a86632"][i])
  tile("strap",92,82,9,6)
  rect(92,82,9,6,"50291e")
  rect(92,82,9,4,"995630")
  line(92,82,9,"d99960")
  rect(95,83,3,2,"eec071")
  const solid={back:"48281d",recess:"663622",oak:"93502a",cut:"b6713c",
    rim:"cd8741",metal:"ac6b33",pad:"d9ac72",leaf:"ffdf9c",point:"393034",
    red:"ae382d",pink:"ffab94",tip:"f1ba79"}
  for(const [i,[name,c]] of Object.entries(solid).entries()){
    const x=(i%8)*16, y=96+Math.floor(i/8)*16
    rect(x,y,16,16,c)
    tile(name,x+4,y+4,8,8)
  }
  png("block/"+atlas)

  const {part,geometry}=wallParts(uv)
  // From the front, left to right. The whole board fits the old selection box.
  part("mount",1.125,4.125,15.5,13.75,6.75,.5,"back",{north:"recess",south:"grain"})
  part("crest",1,10,14.75,14,1,.75,"oak",{north:"crown",up:"grain",down:"back"})
  part("ledge",1,4,14.5,14,.75,1,"oak",{north:"sill",up:"cut",down:"back"})
  for(const x of [1.125,14.125]){
    part("upright",x,4.75,14.875,.75,5.25,.625,"oak",{north:"post",east:"side",west:"side"})
    for(const y of [4.875,9.375])
      part("peg",x+.125,y,14.75,.5,.5,.125,"back",{north:"pin"})
  }
  part("nameplate",4.25,9.875,14.5,7.5,1.125,.25,"recess",{north:"plaque",up:"cut"})
  part("spare sheets",2.25,4.75,15.3125,10.5,5.125,.1875,"pad")
  part("weekly chart",2.125,4.875,15.125,10.5,5,.1875,"leaf",{north:"roster"})
  for(const x of [2.5,11.625]){
    part("anchor",x,9.875,15.125,.75,.125,.375,"metal")
    part("clip",x,9.5,14.75,.75,.5,.375,"metal",{north:"hinge",up:"leaf"})
  }
  // Two sides of the leather loop contact the back panel and hold the pencil.
  part("lacquered pencil",13.125,5.875,14.875,.625,3.5,.625,"red",{north:"pencil",up:"pink"})
  part("cut cedar",13.25,5.5,15,.375,.375,.375,"tip")
  part("graphite",13.375,5.25,15.125,.125,.25,.125,"point")
  for(const x of [12.875,13.75])part("loop return",x,7,14.875,.25,.75,.625,"recess")
  part("leather loop",12.875,7,14.625,1.125,.75,.25,"recess",{north:"strap",up:"cut"})

  const texture="maid_restaurant_business:block/"+atlas
  const model={parent:"minecraft:block/block",textures:{atlas:texture,particle:texture},elements:geometry()}
  function write(folder){
    const data=JSON.stringify(model,null,2)
      .replace(/\[\s+(-?[0-9.]+(?:,\s+-?[0-9.]+)+)\s+\]/g,(_,s)=>"["+s.replace(/,\s+/g,", ")+"]")
    emit("models/"+folder+"/schedule_board.json",data+"\n")
  }
  write("block")
  // The held and inventory models rotate around the middle of the frame.
  for(const el of model.elements){
    el.from[2]-=7.25
    el.to[2]-=7.25
  }
  const view=(yaw,y,scale)=>({rotation:[0,yaw,0],translation:[0,y,0],scale:[scale,scale,scale]})
  model.display={
    gui:view(180,.55,1.1), ground:view(180,3,.35), fixed:view(180,0,.55),
    thirdperson_righthand:view(160,2,.45), thirdperson_lefthand:view(160,2,.45),
    firstperson_righthand:view(172,0,.55), firstperson_lefthand:view(172,0,.55)
  }
  write("item")
}
scheduleBoard()
