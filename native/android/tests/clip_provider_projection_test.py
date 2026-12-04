#!/usr/bin/env python3
"""JVM regression against the real provider using minimal Android interface stubs."""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
PROVIDER = ROOT / 'src/ai/onezion/phoneclip/ClipProvider.java'
SOURCES = {
    'android/content/Context.java': '''package android.content;
public class Context { public java.io.File getFilesDir() { return new java.io.File(System.getProperty("fixture.dir")); } }''',
    'android/content/ContentProvider.java': '''package android.content;
import android.net.Uri; import android.database.Cursor;
public abstract class ContentProvider {
 public Context getContext() { return new Context(); }
 public abstract boolean onCreate();
 public abstract Cursor query(Uri u,String[] p,String s,String[] a,String o);
 public abstract String getType(Uri u);
 public abstract Uri insert(Uri u,ContentValues v);
 public abstract int delete(Uri u,String s,String[] a);
 public abstract int update(Uri u,ContentValues v,String s,String[] a);
 public abstract android.os.ParcelFileDescriptor openFile(Uri u,String m) throws java.io.FileNotFoundException;
}''',
    'android/content/ContentValues.java': 'package android.content; public class ContentValues {}',
    'android/database/Cursor.java': 'package android.database; public interface Cursor {}',
    'android/database/MatrixCursor.java': '''package android.database;
public class MatrixCursor implements Cursor {
 public final String[] columns; public Object[] row;
 public MatrixCursor(String[] cols) { columns = cols; }
 public void addRow(Object[] v) { if (v.length!=columns.length) throw new AssertionError("row count"); row=v; }
}''',
    'android/net/Uri.java': '''package android.net;
public class Uri { final String p; public Uri(String path) { p=path; }
 public String getPath() { return p; } public String toString() { return p; }
 public String getScheme() { return "content"; }
 public String getAuthority() { return "ai.onezion.phoneclip.files"; }
}''',
    'android/os/ParcelFileDescriptor.java': '''package android.os;
public class ParcelFileDescriptor {
 public static final int MODE_READ_ONLY=1;
 public static ParcelFileDescriptor open(java.io.File f,int mode) { return new ParcelFileDescriptor(); }
}''',
    'android/provider/OpenableColumns.java': '''package android.provider;
public interface OpenableColumns { String DISPLAY_NAME="_display_name", SIZE="_size"; }''',
    'ProjectionTest.java': '''import java.util.Arrays;
import android.net.Uri; import android.database.MatrixCursor;
import ai.onezion.phoneclip.ClipProvider;
public class ProjectionTest {
 static int pass, fail;
 static void test(boolean ok, String what) {
   System.out.println((ok ? "PASS: " : "FAIL: ") + what);
   if (ok) pass++; else fail++;
 }
 static MatrixCursor read(ClipProvider p, String path, String[] cols) {
   return (MatrixCursor) p.query(new Uri(path),cols,null,null,null);
 }
 static boolean tuple(MatrixCursor m, String[] c, Object[] v) {
   return m != null && Arrays.equals(m.columns,c) && Arrays.equals(m.row,v);
 }
 public static void main(String... args) {
   var p=new ClipProvider(); String path="/share/sample.txt";
   test(tuple(read(p,path,null),new String[]{"_display_name","_size"},new Object[]{"sample.txt",9L}),"default openable columns");
   test(tuple(read(p,path,new String[]{"_size"}),new String[]{"_size"},new Object[]{9L}),"size projection is first and only column");
   test(tuple(read(p,path,new String[]{"_size","_display_name"}),new String[]{"_size","_display_name"},new Object[]{9L,"sample.txt"}),"projection order retained");
   var missing=read(p,"/share/missing.txt",new String[]{"_size"});
   test(missing!=null && missing.row==null && Arrays.equals(missing.columns,new String[]{"_size"}),"missing file has no metadata row");
   System.out.printf("RESULT: %d passed, %d failed%n",pass,fail);
   if (fail!=0) System.exit(1);
 }
}''',
}

with tempfile.TemporaryDirectory(prefix='onezion-cursor-test-') as tmp:
    base = Path(tmp)
    paths = []
    for rel, text in SOURCES.items():
        path = base / rel
        path.parent.mkdir(exist_ok=True, parents=True)
        path.write_text(text)
        paths.append(str(path))
    (base / 'share').mkdir()
    (base / 'share/sample.txt').write_bytes(b'synthetic')
    subprocess.run(['javac', '--release', '17', '-d', str(base), str(PROVIDER), *paths], check=True)
    subprocess.run(['java', '-Dfixture.dir=' + str(base), '-cp', str(base), 'ProjectionTest'], check=True)
