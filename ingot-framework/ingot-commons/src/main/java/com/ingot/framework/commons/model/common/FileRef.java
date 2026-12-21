package com.ingot.framework.commons.model.common;

import java.io.IOException;
import java.io.Serializable;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;

/**
 * <p>只投影引用标识。新上传的内容不可变，替换产生新引用。</p>
 * @author jy
 * @since 1.0.0
 */
public record FileRef(String refId, String version) implements Serializable {
    public static FileRef of(String value) {
        return value!=null && value.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                ? new FileRef(value,"1") : null;
    }

    public static String id(FileRef ref) { return ref==null?null:ref.refId(); }

    /** 数据库行的受控字段在完成字段投影后才会被写出。 */
    public static class Avatar extends JsonSerializer<String> {
        @Override public void serialize(String id,JsonGenerator out,SerializerProvider serializers) throws IOException {
            out.writeObject(of(id));
        }
    }

    /** 应用图标仅允许引用和 Iconify 名称。 */
    public static final class Icon extends Avatar {
        @Override public void serialize(String value,JsonGenerator out,SerializerProvider serializers) throws IOException {
            if (value.matches("[a-z0-9][a-z0-9-]*:[a-z0-9][a-z0-9-]*")) out.writeString(value);
            else super.serialize(value,out,serializers);
        }
    }
}
