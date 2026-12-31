import com.jkc.remote.simple.AdbSpake2;
import java.io.*;
import java.nio.file.*;
public class Spake2VectorTest {
  static byte[] h(String s){ if(s.isEmpty()) return new byte[0]; byte[] b=new byte[s.length()/2]; for(int i=0;i<b.length;i++) b[i]=(byte)Integer.parseInt(s.substring(2*i,2*i+2),16); return b; }
  static boolean eq(byte[]a, byte[]b){ return java.util.Arrays.equals(a,b); }
  public static void main(String[] a) throws Exception {
    int n=0, pass=0;
    for(String line: Files.readAllLines(Paths.get(a[0]))) {
      if(line.trim().isEmpty()) continue; n++;
      String[] c=line.split("\t");
      byte[] passwd=h(c[0]), an=h(c[1]), bn=h(c[2]), ar=h(c[3]), br=h(c[4]);
      boolean adh=c[5].equals("1"), bdh=c[6].equals("1");
      AdbSpake2 A=new AdbSpake2(AdbSpake2.ALICE, an, bn); A.setPasswordScalarHack(!adh);
      AdbSpake2 B=new AdbSpake2(AdbSpake2.BOB, bn, an); B.setPasswordScalarHack(!bdh);
      byte[] am=A.generateMessage(passwd, ar), bm=B.generateMessage(passwd, br);
      boolean ok = eq(am,h(c[7])) && eq(bm,h(c[8]));
      byte[] ak=A.processMessage(bm), bk=B.processMessage(am);
      ok = ok && eq(ak,h(c[9])) && eq(bk,h(c[10])) && eq(ak,bk);
      if(ok) pass++; else System.out.println("FAIL vector "+n+" am="+eq(am,h(c[7]))+" bm="+eq(bm,h(c[8]))+" ak="+eq(ak,h(c[9]))+" bk="+eq(bk,h(c[10])));
    }
    System.out.println("SPAKE2 oracle vectors: "+pass+"/"+n);
    if(pass!=n) System.exit(1);
  }
}
