import java.util.concurrent.*;
import java.util.stream.IntStream;
public class Probe2 {
  public static void main(String[] a) throws Exception {
    ForkJoinPool p = ForkJoinPool.commonPool();
    Thread mon = new Thread(() -> {
      long end = System.currentTimeMillis()+8000; int runs=0,cond=0,maxRun=0,cur=0;
      while(System.currentTimeMillis()<end){
        int running=p.getRunningThreadCount(), par=p.getParallelism();
        long q=p.getQueuedTaskCount()+p.getQueuedSubmissionCount();
        boolean c = q>0 && running<par;
        if(c){cur++; cond++; if(cur>maxRun)maxRun=cur;} else cur=0;
        try{Thread.sleep(10);}catch(Exception e){}
      }
      System.out.println("Probe2 condSamples="+cond+" maxConsecutive10ms="+maxRun+" (>=200ms equivalent if >=20)");
    });
    mon.start(); Thread.sleep(300);
    var jobs=new java.util.ArrayList<Thread>();
    for(int r=0;r<16;r++){ Thread t=new Thread(()-> IntStream.range(0,6).parallel().forEach(i->{ try{Thread.sleep(150);}catch(Exception e){} })); t.start(); jobs.add(t); }
    for(Thread t:jobs) t.join(); Thread.sleep(3000); mon.join(6000);
  }
}