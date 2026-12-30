import java.util.concurrent.*;
import java.util.stream.IntStream;
public class Probe3 {
  public static void main(String[] a) throws Exception {
    ForkJoinPool p = ForkJoinPool.commonPool();
    ExecutorService http = Executors.newCachedThreadPool(r -> { Thread t=new Thread(r,"real-http"); t.setDaemon(false); return t; });
    Thread mon = new Thread(() -> {
      long end = System.currentTimeMillis()+9000; int cond=0,maxRun=0,cur=0,zeroQ=0,gePar=0;
      while(System.currentTimeMillis()<end){
        int running=p.getRunningThreadCount(), par=p.getParallelism();
        long q=p.getQueuedTaskCount()+p.getQueuedSubmissionCount();
        boolean c = q>0 && running<par;
        if(c){cur++; cond++; if(cur>maxRun)maxRun=cur;} else cur=0;
        if(q==0) zeroQ++; if(running>=par) gePar++;
        try{Thread.sleep(10);}catch(Exception e){}
      }
      System.out.println("Probe3 cond="+cond+" maxConsec10ms="+maxRun+" zeroQ-samples="+zeroQ+" running>=par-samples="+gePar);
    });
    mon.start(); Thread.sleep(300);
    var futs=new java.util.ArrayList<Future<?>>();
    for(int r=0;r<16;r++){ final int id=r; futs.add(http.submit(() -> IntStream.range(0,6).parallel().forEach(i->{ try{Thread.sleep(150);}catch(Exception e){} }))); }
    for(Future<?> f:futs) f.get();
    Thread.sleep(4000); mon.join(6000); http.shutdownNow();
  }
}