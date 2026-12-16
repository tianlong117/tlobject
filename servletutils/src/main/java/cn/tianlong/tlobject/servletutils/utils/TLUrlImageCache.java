package cn.tianlong.tlobject.servletutils.utils;


import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import net.coobird.thumbnailator.Thumbnails;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.HashMap;

import static cn.tianlong.tlobject.cache.TLParamString.CACHE_P_CACHENAME;
import static cn.tianlong.tlobject.servletutils.utils.TLParamString.*;

public class TLUrlImageCache extends TLUrlFileCache {


    public TLUrlImageCache() {
        super();
    }

    public TLUrlImageCache(String name) {
        super(name);
    }

    public TLUrlImageCache(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }


    protected String afterSaveFile(String cacheFileName, TLMsg msg) {
        int height;
        int width;
        if(msg.isNull(URLIMAGE_P_HEIGHT) && msg.isNull(URLIMAGE_P_WIDTH))
        {
            String cacheName = (String) msg.getParam(CACHE_P_CACHENAME);
            if(cacheTables !=null)
            {
                HashMap<String, String> dataHash=cacheTables.get(cacheName);
                if(dataHash!=null)
                {
                    if(dataHash.get(URLIMAGE_P_HEIGHT)!= null && dataHash.get(URLIMAGE_P_WIDTH)!= null)
                    {
                        height= Integer.parseInt(dataHash.get(URLIMAGE_P_HEIGHT));
                        width=  Integer.parseInt(dataHash.get(URLIMAGE_P_WIDTH));
                    }
                    else
                        return cacheFileName;
                }
                else
                    return cacheFileName;
            }
            else
                return cacheFileName;
        }
        else {
            height=  msg.getIntParam(URLIMAGE_P_HEIGHT,0);
            width= msg.getIntParam(URLIMAGE_P_WIDTH,0);
        }
        if(height==0 || width ==0)
            return cacheFileName ;
        float quality =1.0F ;
        if(!msg.isNull(URLIMAGE_P_QUALITY))
        {
            // 参数可能来自配置/HTTP（String）或 gson（Double）；(float) 直接强转会 CCE
            Object qObj = msg.getParam(URLIMAGE_P_QUALITY);
            if (qObj instanceof Number)
                quality = ((Number) qObj).floatValue();
            else if (qObj != null) {
                try { quality = Float.parseFloat(String.valueOf(qObj).trim()); }
                catch (NumberFormatException ignored) { }
            }
            if (quality <= 0 || quality > 1.0F)
                quality = 1.0F;
        }
        String outputFile;
        String explicit = msg.getStringParam(URLIMAGE_P_OUTFILE, null);
        if (explicit != null && !explicit.trim().isEmpty()) {
            // 显式 outfile 必须仍落在 cachePath 内，不能由消息参数任意覆盖目录外文件
            File requested = new File(explicit.trim());
            File baseDir = (cachePath != null && !cachePath.isEmpty())
                    ? new File(cachePath) : new File(cacheFileName).getParentFile();
            if (!requested.isAbsolute() && baseDir != null)
                requested = new File(baseDir, explicit.trim());
            String contained = containedCachePath(
                    cachePath != null && !cachePath.isEmpty()
                            ? cachePath
                            : (baseDir == null ? null : baseDir.getPath()),
                    requested.getPath());
            if (contained == null) {
                putLog("URLImageCache outfile escapes cachePath, reject: " + explicit,
                        LogLevel.WARN, "afterSaveFile");
                return cacheFileName;
            }
            outputFile = contained;
        } else {
            // 默认不覆盖原图缓存：按本次尺寸/质量生成独立变体文件，缓存命中后换参数仍能重新缩放
            outputFile = imageVariantPath(cacheFileName, height, width, quality);
        }
        return compressPic(cacheFileName,outputFile,height,width,quality) ;
    }
    /** 图片变体输出路径：保留原缓存文件作为原图，后缀含尺寸/质量与合法图片扩展名 */
    private static String imageVariantPath(String cacheFileName, int height, int width, float quality) {
        String ext = imageExtension(cacheFileName);
        if (ext == null) ext = "png";
        String q = "";
        if (quality < 1.0f)
            q = ".q" + Math.round(quality * 100f);
        return cacheFileName + ".w" + width + "h" + height + q + "." + ext;
    }

    /** 从缓存文件名（可能是编码过 query 的 URL 派生名）提取图片扩展名 */
    private static String imageExtension(String name) {
        if (name == null) return null;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        int dot = name.lastIndexOf('.');
        if (dot <= slash || dot == name.length() - 1) return null;
        String ext = name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        int cut = ext.length();
        int pct = ext.indexOf('%');
        if (pct >= 0) cut = Math.min(cut, pct);
        int amp = ext.indexOf('&');
        if (amp >= 0) cut = Math.min(cut, amp);
        int eq = ext.indexOf('=');
        if (eq >= 0) cut = Math.min(cut, eq);
        ext = ext.substring(0, cut);
        switch (ext) {
            case "jpg": case "jpeg": case "png": case "gif": case "bmp": case "webp":
                return ext;
            default:
                return null;
        }
    }

    public String compressPic(String inputFile, String outputFile, int height,int width, float quality) {
        if(inputFile ==null || inputFile.isEmpty())
            return null ;
        File input = new File(inputFile);
        if(!input.exists())
            return null ;
        if (outputFile == null || outputFile.isEmpty())
            outputFile = inputFile;
        File output = new File(outputFile);
        boolean wrote = false;
        try {
            Thumbnails.Builder<File> fileBuilder = Thumbnails.of(input).scale(1.0).outputQuality(1.0);
            BufferedImage src = fileBuilder.asBufferedImage();
            if(src.getHeight(null) >height || src.getWidth(null) > width) {
                Thumbnails.Builder<File> builder = Thumbnails.of(input);
                // Thumbnailator 的签名是 size(width, height)：原来传 (height, width)，非方图会按错误的长宽比缩放
                builder.size(width, height); //取最大的尺寸变成size，然后等比缩放
                builder.outputQuality(quality).toFile(outputFile);
                wrote = true;
            } else if(quality <1.0){
                Thumbnails.of(input).scale(1.0).outputQuality(quality).toFile(outputFile);
                wrote = true;
            }
            // 没走压缩分支且输出路径不存在（OUT_FILE 指定了别的路径）→ 回退原图，
            // 不能让调用方拿到一个不存在的文件路径
            if (wrote || output.exists())
                return outputFile;
            return inputFile;
        } catch (IOException e) {
          putLog("compress image is error:"+inputFile,LogLevel.ERROR,"compressPic");
          if (!output.equals(input)) {
              try { output.delete(); } catch (Exception ignored) { }
          }
        }
        return inputFile;
    }
}