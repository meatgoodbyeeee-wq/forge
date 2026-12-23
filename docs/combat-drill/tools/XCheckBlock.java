package xc;
import forge.ai.combatdrill.CombatDrillSolver;
import forge.ai.combatdrill.CombatDrillSolver.*;
import java.nio.file.*; import java.util.*;
/** Block choice against the JS engine: with the sides mirrored, the best block's value must be minus JS's attack value. */
public class XCheckBlock {
  public static void main(String[] a) throws Exception {
    int ok=0,bad=0,replay=0,kept=0;
    for(String line:Files.readAllLines(Paths.get(a[0]))){
      String[] p=line.split("\\|"); int ply=Integer.parseInt(p[0]); String[] l=p[1].split(",");
      Creature[] att=Arrays.stream(p[3].split(";")).map(XCheck::dec).toArray(Creature[]::new);
      Creature[] def=Arrays.stream(p[4].split(";")).map(XCheck::dec).toArray(Creature[]::new);
      State st=new State((1<<def.length)-1,(1<<att.length)-1,Integer.parseInt(l[1]),Integer.parseInt(l[0]),1,Integer.parseInt(p[2]));
      int[] none=new int[def.length]; Arrays.fill(none,-1);
      for(String o:p[5].split(" ")){
        int mask=Integer.parseInt(o.split(":")[0]), js=Integer.parseInt(o.split(":")[1]);
        BlockChoice c=new CombatDrillSolver(def,att,ply).chooseBlock(st,mask,none);
        if(c.value==-js) ok++; else if(bad++<5) System.out.println(line+" mask "+mask+" got "+c.value);
        CombatDrillSolver s=new CombatDrillSolver(def,att,ply);
        if(s.blockValue(st,mask,c.blocks)!=c.value) replay++;
        if(!Arrays.equals(s.chooseBlock(st,mask,c.blocks).blocks,c.blocks)) kept++;
      }
    }
    System.out.printf("ok=%d bad=%d replayBad=%d notKept=%d%n",ok,bad,replay,kept);
  }
}
