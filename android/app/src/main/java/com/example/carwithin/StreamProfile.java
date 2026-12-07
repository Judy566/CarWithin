package com.example.carwithin;

public record StreamProfile(int width, int height, int fps, int bitrate, int rotation, Scale scale, Codec codec, int jpegQuality, Transport transport, boolean manualSize) {
    /** Temporary product gate. Set true to restore Ninebot 4.3 UI, preset and saved profiles. Protocol sources stay intact. */
    public static final boolean NINEBOT_JPEG43_ENABLED = true;
    public boolean isAvailable(){return NINEBOT_JPEG43_ENABLED || codec!=Codec.JPEG || transport==Transport.TAILING_TCP;}
    public enum Codec { H264, JPEG }
    public enum Scale { FIT, CROP, STRETCH }
    /** DIRECT sends the private RTP straight to UDP 5012 (five-inch / 4.3-inch). KCP wraps it in
     *  the ikcp conv=3 reliable layer the seven-inch meter requires on the same port. */
    public enum Transport { DIRECT, KCP, TAILING_TCP, ZEEHO_TCP, CFMOTO_TCP }
    public StreamProfile(int width,int height,int fps,int bitrate,int rotation,Scale scale,Codec codec,int jpegQuality,Transport transport) {
        this(width,height,fps,bitrate,rotation,scale,codec,jpegQuality,transport,false);
    }
    public StreamProfile(int width,int height,int fps,int bitrate,int rotation,Scale scale) {
        this(width,height,fps,bitrate,rotation,scale,Codec.H264,80,Transport.DIRECT);
    }
    public StreamProfile(int width,int height,int fps,int bitrate,int rotation,Scale scale,Codec codec,int jpegQuality) {
        this(width,height,fps,bitrate,rotation,scale,codec,jpegQuality,Transport.DIRECT);
    }
    public static StreamProfile defaults() {
        return h264(848,480);
    }
    /** Seven-inch iOS capture: 1024×600 Baseline L3.1 carried over KCP (conv=3). Nominal 25 FPS from
     *  the decoder; bitrate still unverified so it keeps the shared 2 Mbps default. */
    public static StreamProfile sevenInch() {
        return new StreamProfile(1024,600,25,2000000,0,Scale.FIT,Codec.H264,80,Transport.KCP);
    }
    private static StreamProfile h264(int width, int height) {
        return new StreamProfile(width,height,20,2000000,0,Scale.FIT);
    }
    public static StreamProfile jpeg43(){return new StreamProfile(480,272,10,1500000,0,Scale.FIT,Codec.JPEG,80);}
    public static StreamProfile tailing43(){return new StreamProfile(480,272,20,1500000,0,Scale.FIT,Codec.JPEG,80,Transport.TAILING_TCP);}
    public static StreamProfile zeeho62(){return new StreamProfile(1024,480,25,2500000,0,Scale.FIT,Codec.H264,80,Transport.ZEEHO_TCP);}
    /** 春风 5 寸原生 800×386，25 FPS / 2.5 Mbit/s；码率按仪表报的帧率线性换算。
     *  车联只给 848×480（高度最小 480，无法再小），若按 CROP 会裁掉上下各约 47 行（约 20% 内容），
     *  改为 STRETCH 把 848×480 整幅压进 800×386：内容不丢，代价是纵向略扁。 */
    public static StreamProfile cfmoto5(){return new StreamProfile(800,386,25,2500000,0,Scale.STRETCH,Codec.H264,80,Transport.CFMOTO_TCP);}
    /** 春风 6.2 寸原生 1024×515，按 1024×516 编码。车联画布是 1024×576，
     *  横向宽度本来就一致，改 STRETCH 只做纵向压缩（576→516，约 10%）即可不裁不丢内容。 */
    public static StreamProfile cfmoto62(){return new StreamProfile(1024,516,30,3200000,0,Scale.STRETCH,Codec.H264,80,Transport.CFMOTO_TCP);}
    /** 春风 5 寸老面板（含 800MT / 700MT 与 EasyConn 族）：原生 800×480，25 FPS / 2.5 Mbit/s。 */
    public static StreamProfile cfmoto480(){return new StreamProfile(800,480,25,2500000,0,Scale.STRETCH,Codec.H264,80,Transport.CFMOTO_TCP);}
    /** 春风 5 寸 675SR-R / MotoPlay：实机协商下来是 800×400，25 FPS / 2.5 Mbit/s。 */
    public static StreamProfile cfmoto400(){return new StreamProfile(800,400,25,2500000,0,Scale.STRETCH,Codec.H264,80,Transport.CFMOTO_TCP);}
    /** 春风 6.2 寸老面板：原生 1024×480，25 FPS / 3 Mbit/s。 */
    public static StreamProfile cfmoto6Old(){return new StreamProfile(1024,480,25,3000000,0,Scale.STRETCH,Codec.H264,80,Transport.CFMOTO_TCP);}
    /** 其它 PXC 车型：尺寸、帧率、码率都等仪表在媒体配置里报，0 表示“自动”，仅作握手前的占位值。 */
    /** 仪表只报尺寸和帧率、不报码率：按 0.25 bit/像素估一个，夹在 1.2–6 Mbit/s。
     *  1024×516@30 ≈ 3.96M、800×386@25 ≈ 1.93M。 */
    /** 码率上限按画面估算：宽×高×帧率×0.18，夹 1.2M–3.2M（VBR，静止画面用不到上限）。 */
    public static int estimateBitrate(int width,int height,int fps) {
        long bits=(long)width*(long)height*(long)Math.max(5,Math.min(60,fps))*18L/100L;
        return (int)Math.max(1_200_000L,Math.min(3_200_000L,bits));
    }
    public static StreamProfile pxcAuto(){return new StreamProfile(1024,600,0,0,0,Scale.STRETCH,Codec.H264,80,Transport.CFMOTO_TCP);}
    /** 其它 PXC 车型手动画布：宽高由用户填，帧率/码率仍跟仪表；manualSize=true 表示编码尺寸也要按它来。 */
    public static StreamProfile pxcManual(int width,int height){return new StreamProfile(width,height,0,0,0,Scale.STRETCH,Codec.H264,80,Transport.CFMOTO_TCP,true);}
    public String label(){return transport==Transport.CFMOTO_TCP?"春风 "+width+"×"+height+" H.264 / PXC":transport==Transport.ZEEHO_TCP?"极核 6.2 寸 H.264 / TCP":transport==Transport.TAILING_TCP?"台铃 4.3 寸 JPEG / TCP":codec==Codec.JPEG?"九号 4.3 寸 JPEG（测试）":transport==Transport.KCP?"九号 7 寸 H.264 / KCP（实验）":"九号 H.264";}
    public String encode(){return width+","+height+","+fps+","+bitrate+","+rotation+","+scale.ordinal()+","+codec.ordinal()+","+jpegQuality+","+transport.ordinal();}
    public static StreamProfile decode(String text) {
        String[] v=text.split(",");
        if(v.length!=6 && v.length!=8 && v.length!=9)throw new IllegalArgumentException("配置字段不完整");
        return new StreamProfile(Integer.parseInt(v[0]),Integer.parseInt(v[1]),Integer.parseInt(v[2]),Integer.parseInt(v[3]),Integer.parseInt(v[4]),Scale.values()[Integer.parseInt(v[5])],v.length>=8?Codec.values()[Integer.parseInt(v[6])]:Codec.H264,v.length>=8?Integer.parseInt(v[7]):80,v.length==9?Transport.values()[Integer.parseInt(v[8])]:Transport.DIRECT);
    }
    public boolean requiresLevel4() {
        return avcLevel()>=40;
    }
    public int avcLevel() {
        int w=(width+15)/16,h=(height+15)/16,mb=w*h;
        if(mb<=1620 && mb*fps<=40500 && w*w<=1620*8 && h*h<=1620*8)return 30;
        if(mb<=3600 && mb*fps<=108000 && w*w<=3600*8 && h*h<=3600*8)return 31;
        return 40;
    }
    public StreamProfile {
        if(transport==Transport.ZEEHO_TCP && (codec!=Codec.H264 || width!=1024 || height!=480))
            throw new IllegalArgumentException("极核 TCP 模式需要 1024×480 H.264");
        if(transport==Transport.TAILING_TCP && codec!=Codec.JPEG)throw new IllegalArgumentException("台铃TCP模式仅支持JPEG");
        if(transport==Transport.CFMOTO_TCP && codec!=Codec.H264)throw new IllegalArgumentException("春风PXC模式仅支持H.264");
        if(width<64||height<64||width>1920||height>1920||(long)width*height>2073600||width%2!=0||height%2!=0)
            throw new IllegalArgumentException("宽高须为64–1920之间的偶数，总像素不超过1920×1080");
        // fps=0 / bitrate=0 是“跟随仪表”的自动标记，只在 PXC 会话里由媒体配置填上，其它传输仍要求显式值。
        boolean auto = transport==Transport.CFMOTO_TCP && (fps==0||bitrate==0);
        if(!auto && (fps<5||fps>30||bitrate<250000||bitrate>8000000)) throw new IllegalArgumentException("帧率5–30，码率250–8000kbps，旋转0/90/180/270度");
        if(auto && (fps<0||fps>30||bitrate<0||bitrate>8000000)) throw new IllegalArgumentException("自动档只允许 fps/码率留 0 或落在 5–30 / 250–8000kbps");
        if(rotation%90!=0||rotation<0||rotation>270||scale==null||codec==null||transport==null||jpegQuality<30||jpegQuality>95)
            throw new IllegalArgumentException("旋转0/90/180/270度，画质30–95");
    }
    /** Output placement in display coordinates, independent of Android so scaling can be tested. */
    public float[] rect(int sourceWidth,int sourceHeight) {
        return rect(sourceWidth,sourceHeight,width,height);
    }
    /** 按真实画布尺寸算放置区域：会话协商出来的编码画布可能和预设不同（例如仪表报 1024×600）。 */
    public float[] rect(int sourceWidth,int sourceHeight,int targetWidth,int targetHeight) {
        if(sourceWidth<=0||sourceHeight<=0||targetWidth<=0||targetHeight<=0)
            throw new IllegalArgumentException("源或目标尺寸无效");
        int w=rotation%180==0?sourceWidth:sourceHeight,h=rotation%180==0?sourceHeight:sourceWidth;
        if(scale==Scale.STRETCH)return new float[]{0,0,targetWidth,targetHeight};
        float ratio=scale==Scale.FIT?Math.min((float)targetWidth/w,(float)targetHeight/h):Math.max((float)targetWidth/w,(float)targetHeight/h);
        float rw=w*ratio,rh=h*ratio;
        return new float[]{(targetWidth-rw)/2,(targetHeight-rh)/2,(targetWidth+rw)/2,(targetHeight+rh)/2};
    }
}
