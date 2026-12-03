'use strict';

/**
 * Limiteur de vitesse global (seau de jetons).
 * rate = octets/seconde ; 0 (ou négatif) = illimité.
 */
class SpeedLimiter {
  constructor(rate = 0) {
    this.rate = rate > 0 ? rate : 0;
    this.tokens = this.rate;
    this.last = Date.now();
  }

  setRate(rate) {
    const r = rate > 0 ? rate : 0;
    if (r !== this.rate) {
      this.rate = r;
      this.tokens = Math.min(this.tokens, r || 0);
      this.last = Date.now();
      if (!r) this.tokens = 0;
    }
  }

  _refill() {
    if (!this.rate) return;
    const now = Date.now();
    const elapsed = (now - this.last) / 1000;
    if (elapsed > 0) {
      this.tokens = Math.min(this.rate, this.tokens + elapsed * this.rate);
      this.last = now;
    }
  }

  /** Attend que n octets puissent être consommés. */
  async consume(n) {
    if (!this.rate || n <= 0) return;
    this._refill();
    if (this.tokens >= n) {
      this.tokens -= n;
      return;
    }
    const deficit = n - this.tokens;
    const waitMs = Math.max(5, Math.ceil((deficit / this.rate) * 1000));
    await new Promise((resolve) => setTimeout(resolve, waitMs));
    this._refill();
    this.tokens = Math.max(-n, this.tokens - n);
  }
}

module.exports = { SpeedLimiter };
