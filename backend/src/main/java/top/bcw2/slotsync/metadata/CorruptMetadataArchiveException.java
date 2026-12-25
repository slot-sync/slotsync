package top.bcw2.slotsync.metadata;

/// 归档文件头/版本/校验和/payload 损坏时抛出；调用方必须显式处理，不能当作正常 EOF。
public class CorruptMetadataArchiveException extends IllegalStateException {

    public CorruptMetadataArchiveException(String message) {
        super(message);
    }

    public CorruptMetadataArchiveException(String message, Throwable cause) {
        super(message, cause);
    }
}
