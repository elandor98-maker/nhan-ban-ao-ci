package top.niunaijun.blackbox.fake.device;

public class DeviceSpoofProfile {
    public final String manufacturer, brand, model, device, product, fingerprint, serial, androidId;
    public final String board, hardware, display, buildId, incremental, bootloader;
    public DeviceSpoofProfile(String manufacturer,String brand,String model,String device,String product,String fingerprint,String serial,String androidId){
        this(manufacturer,brand,model,device,product,fingerprint,serial,androidId,device,device,buildIdOf(fingerprint),buildIdOf(fingerprint),incrementalOf(fingerprint),"unknown");
    }
    public DeviceSpoofProfile(String manufacturer,String brand,String model,String device,String product,String fingerprint,String serial,String androidId,String board,String hardware,String display,String buildId,String incremental,String bootloader){
        this.manufacturer=manufacturer;this.brand=brand;this.model=model;this.device=device;this.product=product;
        this.fingerprint=fingerprint;this.serial=serial;this.androidId=androidId;this.board=board;this.hardware=hardware;
        this.display=display;this.buildId=buildId;this.incremental=incremental;this.bootloader=bootloader;
    }
    static String buildIdOf(String fp){try{return fp.split(":")[1].split("/")[1];}catch(Exception e){return "AP1A.240505.005";}}
    static String incrementalOf(String fp){try{return fp.split(":")[1].split("/")[2].split(":")[0];}catch(Exception e){return "11403141";}}
}
