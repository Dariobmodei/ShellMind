package io.github.shellmind;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Consumer;
import static io.github.shellmind.ConversationMaterials.*;

/** Android gives read access only to the items chosen in this single picker. */
final class ConversationFilePicker {
    private static final int REQUEST=26423;
    private Consumer<Intent> pending;
    void open(Activity app,Consumer<Intent> result) {
        check(pending==null,"还有一次资料选择未完成。");
        Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true)
                .putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"image/png","image/jpeg","image/webp","application/pdf",
                        "text/*","application/json","application/javascript","application/yaml","application/octet-stream"})
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        pending=result;
        try { app.startActivityForResult(pick,REQUEST); }
        catch(RuntimeException failed){pending=null;throw new IllegalStateException("未找到可用的系统文件选择器。");}
    }
    boolean result(int request,int code,Intent data) {
        if(request!=REQUEST)return false;
        Consumer<Intent> callback=pending;
        pending=null;
        if(code==Activity.RESULT_OK && data!=null && callback!=null)callback.accept(data);
        return true;
    }
    void close(){pending=null;}

    static List<Item> copy(Activity app,Intent data,int count,int bytes) throws Exception {
        LinkedHashSet<Uri> uris=new LinkedHashSet<>();
        if(data.getData()!=null)uris.add(data.getData());
        ClipData clip=data.getClipData();
        if(clip!=null)for(int i=0;i<clip.getItemCount();i++)uris.add(clip.getItemAt(i).getUri());
        check(!uris.isEmpty() && count+uris.size()<=FILES,"请选择资料，包含草稿一次最多 8 份。");
        ContentResolver resolver=app.getContentResolver();
        File root=new File(app.getCacheDir(),"conversation_materials");
        check(root.isDirectory() || root.mkdirs(),"本机无法暂存，请检查可用空间。");
        File[] orphaned=root.listFiles();
        if(orphaned!=null)for(File old:orphaned)
            if(old.isFile() && old.getName().startsWith("material-") && old.getName().endsWith(".part")
                    && System.currentTimeMillis()-old.lastModified()>86400000L)old.delete();
        List<Item> files=new ArrayList<>();
        try {
            for(Uri uri:uris) {
                check(uri!=null && ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()),"请选择可读取的系统文件。");
                String name=null;
                long expected=-1;
                try(Cursor c=resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE},null,null,null)) {
                    if(c!=null && c.moveToFirst()) {
                        int title=c.getColumnIndex(OpenableColumns.DISPLAY_NAME), size=c.getColumnIndex(OpenableColumns.SIZE);
                        if(title>=0)name=c.getString(title);
                        if(size>=0 && !c.isNull(size))expected=c.getLong(size);
                    }
                }
                String mime=type(name,resolver.getType(uri));
                try(InputStream stream=resolver.openInputStream(uri)) {
                    Item item=Item.copy(root,name,mime,stream,TOTAL-bytes);
                    files.add(item);
                    check(expected<0 || expected==item.size,"文件读取长度和系统记录不符，请重新选择。");
                    bytes+=item.size;
                }
            }
            return files;
        } catch(Exception e) {
            for(Item item:files)item.remove();
            if(e instanceof IllegalStateException)throw e;
            throw new IllegalStateException("读取文件失败，请核对文件是否仍可访问。");
        }
    }
}
