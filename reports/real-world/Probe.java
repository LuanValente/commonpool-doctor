import java.util.concurrent.*;
import java.util.stream.IntStream;
public class Probe {
  public static void main(String[] a) throws Exception {
    ForkJoinPool p = ForkJoinPool.commonPool();
    Thread mon = new Thread(() -> {
      long end = System.currentTimeMillis()+6000;
      while(System.currentTimeMillis()<end){
        try { System.out.printf("active=%d running=%d queuedTask=%d queuedSub=%d pool=%d par=%d%n",
          p.getActiveThreadCount(), p.getRunningThreadCount(), p.getQueuedTaskCount(), p.getQueuedSubmissionCount(), p.getPoolSize(), p.getParallelism()); }catch(Throwable t){}
        try{Thread.sleep(50);}catch(Exception e){}
      }
    });
    mon.setDaemon(true); mon.start();
    Thread.sleep(300);
    var jobs=new java.util.ArrayList<Thread>();
    for(int r=0;r<16;r++){ int id=r; Thread t=new Thread(()-> IntStream.range(0,6).parallel().forEach(i->{ try{Thread.sleep(150);}catch(Exception e){} })); t.start(); jobs.add(t); }
    for(Thread t:jobs) t.join();
    System.out.println("work done");
  }
}