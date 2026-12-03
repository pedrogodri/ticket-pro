package br.furb.ticketpro.inventory.modules.reservations.application;

import br.furb.ticketpro.inventory.modules.reservations.infrastructure.ReservationRepository;
import br.furb.ticketpro.inventory.modules.reservations.infrastructure.ReservationRepository.Expired;
import br.furb.ticketpro.inventory.platform.jobs.PeriodicJob;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Safety net (RFC 0006 §5.7): releases PENDING reservations past their TTL, returns the stock and
 * publishes InventoryReservationExpired in the same transaction. Uses the worker pool; SKIP LOCKED
 * makes it safe in every replica. Pauses between full batches so a backlog does not starve the
 * consumers of connections.
 */
public final class ReservationExpirer implements PeriodicJob {

  private static final Logger log = LoggerFactory.getLogger(ReservationExpirer.class);

  private final DataSource worker;
  private final ReservationRepository reservations;
  private final InventoryEvents events;
  private final Duration interval;
  private final int batchSize;
  private final Duration batchPause;

  public ReservationExpirer(
      DataSource worker,
      ReservationRepository reservations,
      InventoryEvents events,
      Duration interval,
      int batchSize,
      Duration batchPause) {
    this.worker = worker;
    this.reservations = reservations;
    this.events = events;
    this.interval = interval;
    this.batchSize = batchSize;
    this.batchPause = batchPause;
  }

  @Override
  public String name() {
    return "reservation-expirer";
  }

  @Override
  public Duration interval() {
    return interval;
  }

  @Override
  public int batchSize() {
    return batchSize;
  }

  @Override
  public int runOnce() throws SQLException, InterruptedException {
    List<Expired> rows;
    try (Connection c = worker.getConnection()) {
      c.setAutoCommit(false);
      try {
        rows = reservations.releaseExpired(c, batchSize);
        for (Expired row : rows) {
          // RFC 0006 §5.7: reservations keep no correlation_id; the order correlates by orderId.
          events.reservationExpired(
              c, UUID.randomUUID().toString(), row.orderId(), row.reservationId(), row.quantity());
        }
        c.commit();
      } catch (SQLException | RuntimeException e) {
        c.rollback();
        throw e;
      }
    }
    for (Expired row : rows) {
      log.atInfo()
          .addKeyValue("orderId", row.orderId().toString())
          .addKeyValue("reservationId", row.reservationId().toString())
          .addKeyValue("quantity", row.quantity())
          .log("reservation_expired");
    }
    if (rows.size() >= batchSize && !batchPause.isZero()) {
      Thread.sleep(batchPause.toMillis());
    }
    return rows.size();
  }
}
