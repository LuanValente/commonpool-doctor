import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.slf4j.MDC;
public class Stress {
  public static void main(String[] a) throws Exception {
    int reqs = a.length>0?Integer.parseInt(a[0]):64;
    int items = a.length>1?Integer.parseInt(a[1]):12;
    int sleepMs = a.length>2?Integer.parseInt(a[2]):120;
    ExecutorService http = Executors.newFixedThreadPool(64, r->{Thread t=new Thread(r,"stress-http"); t.setDaemon(false); return t;});
    AtomicInteger ok=new AtomicInteger(), err=new AtomicInteger(), leak=new AtomicInteger();
    long t0=System.currentTimeMillis();
    CountDownLatch done=new CountDownLatch(reqs);
    for(int r=0;r<reqs;r++){ final int id=r; http.submit(()->{
      String rid="stress-req-"+id;
      MDC.put("requestId",rid); MDC.put("endpoint","GET /stress");
      try{
        IntStream.range(0,items).parallel().forEach(i->{ try{Thread.sleep(sleepMs);}catch(InterruptedException e){Thread.currentThread().interrupt();} });
        if(!rid.equals(MDC.get("requestId"))) leak.incrementAndGet();
        ok.incrementAndGet();
      }catch(Throwable t){ err.incrementAndGet(); }
      finally { MDC.clear(); done.countDown(); }
    });}
    done.await(15,TimeUnit.MINUTES);
    long wall=System.currentTimeMillis()-t0;
    System.out.printf("STRESS reqs=%d items=%d sleep=%d ok=%d err=%d mdcLeak=%d wallMs=%d%n",reqs,items,sleepMs,ok.get(),err.get(),leak.get(),wall);
    System.out.flush();
    http.shutdown(); Thread.sleep(500);
  }
}
