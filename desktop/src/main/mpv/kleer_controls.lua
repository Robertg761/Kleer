-- Kleer's desktop controls. Draw in mpv's own video surface so the same controls work
-- on the Mac render surface and on the native Windows and Linux video windows.
local mp = require "mp"
local assdraw = require "mp.assdraw"
local overlay = mp.create_osd_overlay("ass-events")
local width, height, scale = 0, 0, 1
local mx, my = -1, -1
local title, subtitle, step, fullscreen = "", "", 10, false
local page, scroll, focus, drag, pressed, hovered
local controls, visibleUntil, opacity = {}, 0, 0
local activate, menuKey
local chapters, languages = {}, {}
local notice, noticeUntil = "", 0
local prompt
local lastVideoClick
local mac = mp.get_property("platform") == "darwin"
local white, mint, ink, secondary = "FAF6F2", "BBE277", "0A0704", "CEC1B4" -- ASS is BGR
local surface, raised, outline = "1E1610", "372A1F", "47392C"
local function clamp(v, lo, hi) return math.max(lo, math.min(v, hi)) end
local function num(name, default) return mp.get_property_number(name, default or 0) end
local function enabled() return mp.get_property("af", ""):find("@kleer%-loudness:") ~= nil end
local function time(t)
    t = math.floor(math.max(0, t))
    if t >= 3600 then return string.format("%d:%02d:%02d", math.floor(t/3600), math.floor(t/60)%60, t%60) end
    return string.format("%d:%02d", math.floor(t/60), t%60)
end
local function speed(v) return string.format("%g×", v) end

-- Never treat a title, a chapter or a track name as ASS markup.
local function literal(s)
    return tostring(s):gsub("[%c]", " "):gsub("\\", "\\\226\128\139"):gsub("{", "\\{"):gsub("}", "\\}")
end
local function shorten(s, n)
    local count = 0
    for i in s:gmatch("()[%z\1-\127\194-\244]") do
        count = count + 1
        if count > n then return s:sub(1, i - 1) .. "…" end
    end
    return s
end
local ass
local function style(color, alpha)
    return string.format("\\bord0\\shad0\\1c&H%s&\\alpha&H%02X&", color or white,
        math.floor(255 * (1 - (alpha or 1) * opacity) + 0.5))
end
local function text(x, y, value, size, align, color, bold, maxWidth)
    ass:new_event()
    ass:pos(x, y)
    ass:an(align or 4)
    -- The static Manrope files share this legacy family name. CoreText's default
    -- fallback for Chinese points at a private system font libass can't read.
    local font = mac and tostring(value):find("[\228-\233][\128-\191][\128-\191]") and "Heiti SC" or "Manrope ExtraLight"
    local clip = maxWidth and string.format("\\clip(%d,0,%d,%d)", x, x + maxWidth, height) or ""
    ass:append(string.format("{%s\\fn%s\\b%d\\fs%d\\q2%s}%s",
        style(color), font, bold and 700 or 500, size, clip, literal(value)))
end
local function begin(color, alpha, blur)
    ass:new_event()
    ass:pos(0, 0)
    ass:an(7)
    ass:append("{" .. style(color, alpha) .. (blur and "\\blur" .. blur or "") .. "}")
    ass:draw_start()
end
local function rect(x, y, w, h, r, color, alpha, blur)
    if w <= 0 or h <= 0 then return end
    begin(color, alpha, blur)
    ass:round_rect_cw(x, y, x+w, y+h, math.min(r, w/2, h/2))
    ass:draw_stop()
end
local function dot(x, y, r, color, alpha) rect(x-r, y-r, 2*r, 2*r, r, color, alpha) end
local function line(x, y, x2, y2, thickness)
    local dx, dy = x2-x, y2-y
    local k = thickness / (2*math.sqrt(dx*dx+dy*dy))
    local a, b = -dy*k, dx*k
    ass:move_to(x+a, y+b)
    ass:line_to(x-a, y-b)
    ass:line_to(x2-a, y2-b)
    ass:line_to(x2+a, y2+b)
end
local function arc(x, y, r, start, stop, thickness)
    local segments = math.ceil(math.abs(stop-start)*5)
    local function point(i, radius)
        local a = start+(stop-start)*i/segments
        return x+radius*math.cos(a), y+radius*math.sin(a)
    end
    ass:move_to(point(0, r+thickness/2))
    for i=1,segments do ass:line_to(point(i, r+thickness/2)) end
    for i=segments,0,-1 do ass:line_to(point(i, r-thickness/2)) end
end

-- All symbols use vector paths. No icon font or platform-specific glyphs are required.
local function icon(name, x, y, color)
    begin(color)
    if name == "back" then
        line(x-11,y,x+10,y,2.3); line(x-11,y,x-2,y-9,2.3); line(x-11,y,x-2,y+9,2.3)
    elseif name == "play" then
        ass:move_to(x-6,y-10); ass:line_to(x+10,y); ass:line_to(x-6,y+10)
    elseif name == "pause" then
        for _,i in ipairs({-5,5}) do ass:round_rect_cw(x+i-2.6,y-9,x+i+2.6,y+9,1.4) end
    elseif name == "skip" or name == "next" then
        ass:move_to(x-10,y-8); ass:line_to(x+1,y); ass:line_to(x-10,y+8)
        if name == "next" then ass:round_rect_cw(x+4,y-8,x+7,y+8,1)
        else ass:move_to(x,y-8); ass:line_to(x+11,y); ass:line_to(x,y+8) end
    elseif name == "forward" or name == "rewind" then
        local d = name == "forward" and 1 or -1
        arc(x,y+1,10.5, d==1 and -0.48 or math.pi*1.5, d==1 and math.pi*1.5 or math.pi*3+0.48, 2)
        ass:move_to(x+4*d,y-9.5); ass:line_to(x-2*d,y-14); ass:line_to(x-2*d,y-5)
    elseif name == "volume" or name == "mute" then
        ass:move_to(x-11,y-4); ass:line_to(x-6,y-4); ass:line_to(x,y-9)
        ass:line_to(x,y+9); ass:line_to(x-6,y+4); ass:line_to(x-11,y+4)
        if name == "mute" then
            line(x+4,y-4,x+11,y+4,2); line(x+4,y+4,x+11,y-4,2)
        else
            arc(x,y,6,-0.8,0.8,2); arc(x,y,11,-0.84,0.84,2)
        end
    elseif name == "loudness" then
        for i,h in ipairs({4,9,6,11,4}) do
            local xx = x+(i-3)*4.6
            ass:round_rect_cw(xx-1.3,y-h,xx+1.3,y+h,1.3)
        end
    elseif name == "tracks" then
        ass:round_rect_cw(x-12,y-9,x+12,y+9,3)
        ass:round_rect_ccw(x-10,y-7,x+10,y+7,1.5)
        for _,offset in ipairs({-4.3,4.3}) do
            local xx = x+offset
            arc(xx,y,3.3,0.72,2*math.pi-0.72,1.8)
        end
    elseif name == "fullscreen" then
        for _,sx in ipairs({-1,1}) do for _,sy in ipairs({-1,1}) do
            local p, q = fullscreen and 4 or 10, fullscreen and 11 or 3
            line(x+sx*(p+(fullscreen and -1 or 1)),y+sy*p,x+sx*q,y+sy*p,2.3)
            line(x+sx*p,y+sy*p,x+sx*p,y+sy*q,2.3)
        end end
    elseif name == "check" then
        line(x-7,y,x-2,y+5,2.2); line(x-2,y+5,x+8,y-6,2.2)
    end
    ass:draw_stop()
    if name == "rewind" or name == "forward" then text(x,y+1,step,13,5,color,true) end
end

-- Build hit areas from the same coordinates as the drawing, including on HiDPI displays.
local function contains(b) return mx >= b.x and my >= b.y and mx < b.x+b.w and my < b.y+b.h end
local function area(id, x, y, w, h, label, value)
    local b = {id=id, x=x, y=y, w=w, h=h, label=label, value=value}
    controls[#controls+1] = b
    if contains(b) then hovered=b; return true end
end
local function button(id, symbol, x, y, label, active)
    local primary = id == "play"
    local hover = area(id, x-23, y-23, 46, 46, label)
    if primary then dot(x, y, 23, hover and "D8F3A6" or mint)
    elseif hover then dot(x,y,21,white,0.16) end
    icon(symbol,x,y,primary and ink or active and mint or white)
end
local function bubble(x,y,s)
    local w = math.min(36+#s*7.5, width-24)
    x = clamp(x,w/2+12,width-w/2-12)
    rect(x-w/2,y-16,w,32,8,surface,0.98)
    text(x,y,s,17,5,white,true)
end

local function toolbar()
    local margin = 36
    local y, bar = height-50, height-99
    local duration, pos = num("duration"), num("time-pos")
    local paused = mp.get_property_bool("pause")
    local volume, muted = num("volume",100), mp.get_property_bool("mute")
    local canSeek = duration>0 and mp.get_property_bool("seekable",true)
    rect(-240,-220,width+480,334,0,ink,0.91,64)
    rect(-240,height-139,width+480,400,0,ink,0.92,66)
    button("back","back",margin+9,46,"Back")
    local space = width-132
    text(margin+43,subtitle ~= "" and 35 or 46,shorten(title,math.floor(space/14)),26,4,white,true,space)
    if subtitle ~= "" then text(margin+43,60,shorten(subtitle,math.floor(space/10)),19,4,secondary,false,space) end

    local bw = width-2*margin
    local over = canSeek and area("seek",margin,bar-13,bw,26)
    local thick = (over or drag=="seek") and 6 or 4
    local fraction = duration>0 and clamp(pos/duration,0,1) or 0
    local buffered = duration>0 and clamp(num("demuxer-cache-time")/duration,0,1) or 0
    rect(margin,bar-thick/2,bw,thick,3,white,0.22)
    rect(margin,bar-thick/2,bw*buffered,thick,3,white,0.31)
    if drag=="seek" then fraction = clamp((mx-margin)/bw,0,1) end
    rect(margin,bar-thick/2,bw*fraction,thick,3,mint)
    if canSeek then
        local preview = duration*clamp((mx-margin)/bw,0,1)
        local chapter
        if #chapters>1 and #chapters<=120 then
            for _,c in ipairs(chapters) do
                if c.time>0 and c.time<duration then rect(margin+bw*c.time/duration-1,bar-thick/2,2,thick,0,ink,0.72) end
                if c.time<=preview then chapter=c.title end
            end
        end
        dot(margin+bw*fraction,bar,(over or drag=="seek") and 7 or 5,mint)
        if over or drag=="seek" then
            local label=time(preview)
            if chapter and chapter~="" then label=label.."  ·  "..shorten(chapter,32) end
            bubble(mx,bar-37,label)
        end
    end

    button("play",paused and "play" or "pause",margin+23,y,paused and "Play" or "Pause")
    local x = margin+23
    if canSeek then
        button("rewind","rewind",x+61,y,"Back "..step.." seconds")
        button("forward","forward",x+111,y,"Forward "..step.." seconds")
        x=x+111
    end
    x=x+59
    button("mute",(muted or volume==0) and "mute" or "volume",x,y,muted and "Unmute" or "Mute")
    x=x+26
    if width >= 840 then
        local volWidth = 86
        local vol = muted and 0 or clamp(volume/100,0,1)
        area("volume",x,y-14,volWidth,28,math.floor(volume+0.5).."%")
        rect(x,y-2,volWidth,4,2,white,0.3)
        rect(x,y-2,volWidth*vol,4,2,white)
        dot(x+volWidth*vol,y,5,white)
        x=x+volWidth+26
    end
    if duration>0 then
        text(x,y,time(pos),18,4,white,true)
        text(x+(pos>=3600 and 70 or pos>=600 and 53 or 43),y,"/  "..time(duration),18,4,secondary)
    else text(x,y,"Live",17,4,mint,true) end
    x=width-margin-11
    button("fullscreen","fullscreen",x,y,fullscreen and "Exit fullscreen" or "Fullscreen")
    button("tracks","tracks",x-55,y,"Audio & subtitles",page=="audio" or page=="sub")
    local loudness = enabled()
    button("loudness","loudness",x-110,y,"Loudness equalization · "..(loudness and "On" or "Off"),loudness)
    if area("speed",x-204,y-22,64,44,"Playback speed") then rect(x-204,y-18,64,36,18,white,0.16) end
    text(x-172,y,speed(num("speed",1)),18,5,page=="speed" and mint or white,true)
    if mp.get_time()<noticeUntil then bubble(width/2,99,notice)
    elseif hovered and hovered.label and not page then bubble(hovered.x+hovered.w/2,bar-37,hovered.label) end
end

-- Keep the button in one place above the timeline, even when moving the pointer brings the toolbar back.
local function episodeButton()
    local x,y = width-214,height-210
    local hover = area("prompt",x,y,178,46,nil,prompt.token)
    rect(x-1,y-1,180,48,24,ink,0.55)
    rect(x,y,178,46,23,hover and "D8F3A6" or mint)
    icon(prompt.label=="Next episode" and "next" or "skip",x+27,y+23,ink)
    text(x+101,y+23,prompt.label,20,5,ink,true)
end

local function options()
    local rows = {}
    if page == "speed" then
        local current = num("speed")
        for _,v in ipairs({0.5,0.75,1,1.25,1.5,1.75,2}) do
            rows[#rows+1] = {label=v==1 and "Normal" or speed(v), value=v, selected=current==v}
        end
        return rows
    end
    if page == "audio" then
        local bypass = mp.get_property("audio-params/format",""):match("^spdif%-")
        rows[1] = {label="Loudness equalization", detail="Softens loud scenes · Stereo output",
            switch=true, selected=enabled(), bypass=bypass}
    else
        rows[1] = {label="Off", value="no", selected=true}
    end
    for _,t in ipairs(mp.get_property_native("track-list",{})) do
        if t.type == page then
            if page=="sub" and t.selected then rows[1].selected=false end
            local lang = languages[t.lang] or (t.lang and t.lang~="und" and t.lang:upper())
            local name = t.title and t.title~="" and t.title~=t.lang and t.title or lang or ("Track "..t.id)
            local extra = {}
            if lang and name:lower()~=lang:lower() then extra[#extra+1] = lang end
            if t.type=="audio" then
                if t.codec then extra[#extra+1]=t.codec:upper() end
                local n=t["demux-channel-count"]
                if n then extra[#extra+1]=({[1]="Mono",[2]="Stereo",[6]="5.1",[8]="7.1"})[n] or n.." ch" end
            elseif t.forced then extra[#extra+1]="Forced" end
            rows[#rows+1] = {label=name, value=t.id, selected=t.selected, detail=table.concat(extra," · ")}
        end
    end
    return rows
end
local function menuCount() return clamp(math.floor((height-260)/50),2,7) end
local function menu()
    local rows = options()
    local rate = page == "speed"
    local w = rate and 200 or 360
    local count = menuCount()
    scroll = clamp(scroll,0,math.max(0,#rows-count))
    local h = 66 + 50*math.min(count,#rows)
    local x, y = width-w-32, height-125-h
    rect(x-1,y-1,w+2,h+2,17,outline,0.95)
    rect(x,y,w,h,16,surface,0.99)
    area("panel",x,y,w,h)
    if rate then text(x+20,y+28,"Playback speed",20,4,white,true)
    else
        for i,tab in ipairs({"audio","sub"}) do
            local left = x+10+(i-1)*(w/2-10)
            local highlight=area(tab,left,y+9,w/2-10,38)
            if page==tab or highlight then rect(left,y+9,w/2-10,38,10,raised,page==tab and 1 or 0.5) end
            text(left+w/4-5,y+28,tab=="sub" and "Subtitles" or "Audio",19,5,page==tab and mint or white,true)
        end
    end
    for i=1,math.min(count,#rows) do
        local row, cy = rows[i+scroll], y+80+(i-1)*50
        local over=area(row.switch and "loudness" or "select",x+9,cy-24,w-18,48,nil,row.value)
        if focus==i+scroll or (not focus and over) then
            rect(x+9,cy-24,w-18,48,9,raised)
        end
        local detail = row.bypass and "Unavailable with audio passthrough" or row.detail
        local two = detail and detail~=""
        local color = row.selected and not row.switch and mint or white
        text(x+20,cy-(two and 10 or 0),shorten(row.label,rate and 12 or 29),19,4,color,true,w-82)
        if two then text(x+20,cy+11,detail,16,4,secondary,false,w-75) end
        if row.switch then
            local on = row.selected and not row.bypass
            rect(x+w-58,cy-10,36,20,10,on and mint or outline)
            dot(x+w-(on and 32 or 48),cy,7,on and ink or white)
        elseif row.selected then icon("check",x+w-32,cy,mint) end
    end
    if #rows>count then
        rect(x+w-6,y+56+scroll*count*50/#rows,3,count*count*50/#rows,1.5,secondary)
    end
end

local function size()
    local w,h = mp.get_osd_size()
    if w<=0 or h<=0 then return false end
    -- Scale with the window, but always reserve enough space for all controls on narrow windows.
    scale = math.min(w/680,h/410,math.max(1,math.min(w/1280,h/720)))
    width, height = math.floor(w/scale+0.5), math.floor(h/scale+0.5)
    return true
end
local function pointer()
    local x,y = mp.get_mouse_pos()
    mx,my = x/scale,y/scale
end
-- Leave room for dialogue above the seek bar. Restore the viewer's own position when
-- the controls hide, unless they have moved the subtitles in the meantime.
local savedSubPos, raisedSubPos
local function subtitleSpace(visible)
    local current = num("sub-pos",100)
    if raisedSubPos and current~=raisedSubPos then
        savedSubPos,raisedSubPos=nil,nil
        return
    end
    local original = savedSubPos or current
    local target = visible and math.min(original,100-math.ceil(100*137/height)) or original
    if current~=target then mp.set_property_number("sub-pos",target) end
    if visible then savedSubPos,raisedSubPos=original,target
    else savedSubPos,raisedSubPos=nil,nil end
end
local function redraw()
    if not size() then return end
    subtitleSpace(opacity>0)
    controls, hovered = {}, nil
    if opacity<=0 and not prompt then
        overlay:remove()
        overlay.data=""
        return
    end
    pointer()
    ass = assdraw.ass_new()
    if opacity>0 then toolbar() end
    if page then menu() end
    if prompt and not page and drag~="seek" then
        local fade=opacity
        opacity=1
        episodeButton()
        opacity=fade
    end
    -- Updating an unchanged overlay asks mpv for another full video frame even while paused.
    -- Keep rebuilding hit areas above, but only submit a new drawing when something changed.
    if overlay.data==ass.text and overlay.res_x==width and overlay.res_y==height then return end
    overlay.res_x, overlay.res_y, overlay.data = width, height, ass.text
    overlay:update()
end

local tick, dirty, lastDraw
tick = mp.add_periodic_timer(1/30,function()
    local now=mp.get_time()
    local remaining = visibleUntil-now
    if page or drag or pressed then remaining=1 end
    opacity = clamp(remaining/0.18,0,1)
    if opacity <= 0 then
        tick:kill()
        redraw()
    elseif dirty or opacity<1 or now-lastDraw>0.10 then
        redraw()
        dirty,lastDraw=false,now
    end
end)
tick:kill()
local function reveal()
    visibleUntil = mp.get_time()+2.7
    dirty=true
    opacity = 1
    if not tick:is_enabled() then tick:resume() end
end
local function point()
    pointer()
    for i=#controls,1,-1 do if contains(controls[i]) then return controls[i] end end
end
local function changePage(nextPage)
    if (page==nil) ~= (nextPage==nil) then
        for _,key in ipairs({"ESC","UP","DOWN","LEFT","RIGHT","ENTER"}) do
            local binding = "menu-"..key
            if nextPage then mp.add_forced_key_binding(key,binding,function() menuKey(key) end)
            else mp.remove_key_binding(binding) end
        end
        -- mpv normally waits until idle to apply key bindings. A fast key press just after
        -- rendering could otherwise seek instead of switching tabs, or be lost on close.
        mp.flush_keybindings()
    end
    page,scroll,focus=nextPage,0,nil
    reveal()
    -- Rebuild hit areas before another press can arrive inside the new menu.
    redraw()
end
local function message(name) mp.commandv("script-message","kleer",name) end
activate = function(b)
    if not b then
        if page then changePage(nil) end
        return
    end
    local id = b.id
    if id=="prompt" then mp.commandv("script-message","kleer","prompt",b.value)
    elseif id=="tracks" then changePage((page~="audio" and page~="sub") and "audio" or nil)
    elseif id=="speed" then changePage(page~="speed" and "speed" or nil)
    elseif id=="audio" or id=="sub" then changePage(id)
    elseif id=="select" then
        if page=="sub" then message("subtitle-selected") end
        mp.set_property(({audio="aid",sub="sid",speed="speed"})[page],tostring(b.value))
        changePage(nil)
    elseif id=="play" then mp.commandv("cycle","pause")
    elseif id=="mute" then mp.commandv("cycle","mute")
    elseif id=="rewind" or id=="forward" then
        mp.commandv("seek", (id=="forward" and 1 or -1)*step,"relative+exact")
    elseif id=="loudness" or id=="fullscreen" or id=="back" then message(id) end
end
menuKey = function(key)
    if not page then return end
    if key=="ESC" then changePage(nil); return end
    if key=="LEFT" or key=="RIGHT" then
        if page~="speed" then changePage(key=="LEFT" and "audio" or "sub") end
        return
    end
    local rows=options()
    focus=clamp(focus or 0,0,#rows)
    if key=="ENTER" and focus>0 then
        local row=rows[focus]
        activate({id=row.switch and "loudness" or "select",value=row.value})
    else
        focus=clamp(focus+(key=="UP" and -1 or 1),1,#rows)
        scroll=clamp(scroll,focus-menuCount(),focus-1)
    end
    reveal()
end
local function adjust(b)
    local fraction=clamp((mx-b.x)/b.w,0,1)
    if b.id=="seek" then
        mp.commandv("seek",fraction*100,"absolute-percent+exact")
    elseif b.id=="volume" then
        mp.set_property_native("mute",false)
        mp.set_property_number("volume",math.floor(fraction*100+0.5))
    end
end
local function mouseButton(event)
    reveal()
    -- A mouse move may already have called reveal(), before the first frame of the toolbar.
    if #controls==0 or controls[1].id=="prompt" then redraw() end
    local b=point()
    if event.event=="down" or event.event=="press" then
        pressed=b
        if b and (b.id=="seek" or b.id=="volume") then
            drag=b.id
            if drag=="volume" then adjust(b) end
        end
    end
    if event.event=="up" or event.event=="press" then
        lastVideoClick = not event.canceled and not pressed and not b and not page and {mx,my} or nil
        if not event.canceled then
            if drag then adjust(pressed)
            elseif not pressed or (b and b.id==pressed.id and b.value==pressed.value) then activate(pressed) end
        end
        drag,pressed=nil,nil
    end
end
local function scrollWheel(delta)
    if page then
        scroll,focus=scroll+delta,nil
    else
        mp.set_property_native("mute",false)
        mp.set_property_number("volume",clamp(num("volume")-delta*4,0,100))
    end
    reveal()
end

mp.register_script_message("kleer-info",function(name,detail,seconds,full)
    title,subtitle,step,fullscreen = name,detail,tonumber(seconds) or 10,full=="yes"
end)
mp.register_script_message("kleer-languages",function(...)
    local names = {...}
    for i=1,#names,2 do languages[names[i]]=names[i+1] end
end)
mp.register_script_message("kleer-notice",function(value)
    notice,noticeUntil=value,mp.get_time()+2
    reveal()
end)
mp.register_script_message("kleer-prompt",function(label,token)
    prompt = label~="" and token and {label=label,token=token} or nil
    redraw()
end)
-- A visible prompt needs a fresh hit area on resize even when the toolbar timer has stopped.
mp.observe_property("osd-dimensions","native",function() if prompt then redraw() end end)
mp.register_event("seek",reveal)
mp.register_event("file-loaded",function()
    title = title~="" and title or mp.get_property("title","Kleer")
    reveal()
end)
local lastX, lastY
mp.add_forced_key_binding("mouse_move","move",function()
    local x,y=mp.get_mouse_pos()
    if lastX~=x or lastY~=y then focus=nil end
    lastX,lastY=x,y
    reveal()
    if drag=="volume" then mx,my=x/scale,y/scale; adjust(pressed) end
end)
mp.add_forced_key_binding("mouse_leave","leave",function()
    pressed,drag=nil,nil
    if not page then visibleUntil=0 end
end)
mp.add_forced_key_binding("mbtn_left","click",mouseButton,{complex=true})
mp.add_forced_key_binding("mbtn_left_dbl","double",function()
    -- mpv can report two fast clicks in different places as a double-click.
    if lastVideoClick and not page and not point() and math.abs(lastVideoClick[1]-mx)<12
        and math.abs(lastVideoClick[2]-my)<12 then message("fullscreen") end
end)
mp.add_forced_key_binding("wheel_up","up",function() scrollWheel(-1) end)
mp.add_forced_key_binding("wheel_down","down",function() scrollWheel(1) end)
mp.observe_property("pause","bool",function() reveal() end)
mp.observe_property("chapter-list","native",function(_,v) chapters=v or {} end)
mp.observe_property("fullscreen","bool",function(_,v) fullscreen=v or false end)
-- Leave the stock controller available if the system mpv cannot load this script.
mp.flush_keybindings()
mp.set_property_native("osd-bar",false)
mp.set_property("osd-align-y","center")
mp.set_property_native("osc",false)
message("controls-ready")
