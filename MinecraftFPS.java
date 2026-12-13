import javax.microedition.midlet.MIDlet;
import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.Display;
import javax.microedition.lcdui.Font;
import javax.microedition.lcdui.Graphics;
import javax.microedition.lcdui.game.GameCanvas;

public class MinecraftFPS extends MIDlet {
    private FpsEkrani ekran;

    protected void startApp() {
        if (ekran == null) {
            ekran = new FpsEkrani();
            Display.getDisplay(this).setCurrent(ekran);
            ekran.baslat();
        }
    }

    protected void pauseApp() {}

    protected void destroyApp(boolean unconditional) {
        if (ekran != null) ekran.durdur();
    }
}

class FpsEkrani extends GameCanvas implements Runnable {
    private volatile boolean calisiyor;
    private int w, h;

    // 1 blok = 1024 fixed-point birim
    private static final int FP = 1024;
    private static final int COLS = 60;
    private int stripW;

    // 256 açılık sin/cos tablosu
    private int[] sinTab = new int[256];
    private int[] cosTab = new int[256];

    // Oyuncu durumu (sonsuz dünya koordinatları)
    private int playerX = 512;
    private int playerY = 512;
    private int playerZ = 1024; // Ayak yüksekliği
    private int velZ = 0;
    private int angle = 0;      // 0..255

    // Tuş durumları
    private boolean tIleri, tGeri, tSol, tSag;

    // Bloklar: 0=Bos, 1=Cimen, 2=Toprak, 3=Tas, 4=Odun, 5=Yaprak
    private static final String[] BLOK_AD = {"", "CIMEN", "TOPRAK", "TAS", "ODUN", "YAPRAK"};
    private static final int[] BLOK_RENK = {0, 0x44AA33, 0x8B5A2B, 0x888888, 0x996633, 0x227722};
    private int seciliBlok = 4;

    // Sonsuz dünyada kırılan/konulan bloklar için sabit hash tablosu
    private static final int MOD_CAP = 512;
    private int[] modX = new int[MOD_CAP];
    private int[] modY = new int[MOD_CAP];
    private int[] modZ = new int[MOD_CAP];
    private byte[] modVal = new byte[MOD_CAP];
    private boolean[] modUsed = new boolean[MOD_CAP];

    // Işın çarpma tamponu (GC üretmemek için sabit)
    private static final int MAX_HITS = 16;
    private int[] hitDist = new int[MAX_HITS];
    private int[] hitZ = new int[MAX_HITS];
    private int[] hitTip = new int[MAX_HITS];
    private int[] hitSide = new int[MAX_HITS];
    private int[] hitX = new int[MAX_HITS];
    private int[] hitY = new int[MAX_HITS];

    // Crosshair hedef bloğu
    private boolean hedefVar = false;
    private int hedefX, hedefY, hedefZ;
    private int koyX, koyY, koyZ;

    private Font kucukFont = Font.getFont(Font.FACE_SYSTEM, Font.STYLE_BOLD, Font.SIZE_SMALL);

    public FpsEkrani() {
        super(false);
        setFullScreenMode(true);
    }

    public void baslat() {
        w = getWidth();
        h = getHeight();
        stripW = w / COLS;
        if (stripW < 1) stripW = 1;

        for (int i = 0; i < 256; i++) {
            double rad = (i * 2.0 * Math.PI) / 256.0;
            sinTab[i] = (int) (Math.sin(rad) * FP);
            cosTab[i] = (int) (Math.cos(rad) * FP);
        }

        // Başlangıç zemini yüksekliğine oturt
        int zemin = zeminYuksekligi(playerX >> 10, playerY >> 10);
        playerZ = (zemin + 1) * FP;

        calisiyor = true;
        new Thread(this).start();
    }

    public void durdur() {
        calisiyor = false;
    }

    // Deterministik 2D hash
    private int hash2D(int x, int y) {
        int n = x * 374761393 + y * 668265263;
        n = (n ^ (n >> 13)) * 1274126177;
        return n ^ (n >> 16);
    }

    // Sonsuz arazi yüksekliği (0 veya 1)
    private int zeminYuksekligi(int wx, int wy) {
        // Başlangıç noktası çevresini düz tut
        if (wx >= -2 && wx <= 2 && wy >= -2 && wy <= 2) return 0;
        int rx = wx >> 2;
        int ry = wy >> 2;
        return ((hash2D(rx, ry) & 3) == 0) ? 1 : 0;
    }

    // Belirli bir koordinatta ağaç gövdesi var mı?
    private boolean agacGovdesiMi(int wx, int wy) {
        if (wx >= -2 && wx <= 2 && wy >= -2 && wy <= 2) return false;
        // Ağaçların birbirine yapışmaması için 3x3 ızgarada tek aday seç
        int gx = (wx >= 0 ? wx / 3 : (wx - 2) / 3);
        int gy = (wy >= 0 ? wy / 3 : (wy - 2) / 3);
        int hVal = hash2D(gx, gy);
        if ((hVal & 3) != 0) return false;
        int tx = gx * 3 + ((hVal >> 2) & 1);
        int ty = gy * 3 + ((hVal >> 3) & 1);
        return (wx == tx && wy == ty);
    }

    private int modSlotBul(int wx, int wy, int wz, boolean bosBul) {
        int idx = ((wx * 73856093) ^ (wy * 19349663) ^ (wz * 83492791)) & (MOD_CAP - 1);
        for (int i = 0; i < MOD_CAP; i++) {
            int s = (idx + i) & (MOD_CAP - 1);
            if (!modUsed[s]) {
                return bosBul ? s : -1;
            }
            if (modX[s] == wx && modY[s] == wy && modZ[s] == wz) {
                return s;
            }
        }
        return -1;
    }

    private void setBlock(int wx, int wy, int wz, byte val) {
        if (wz < 0 || wz > 5) return;
        int s = modSlotBul(wx, wy, wz, true);
        if (s >= 0) {
            modUsed[s] = true;
            modX[s] = wx;
            modY[s] = wy;
            modZ[s] = wz;
            modVal[s] = val;
        }
    }

    private byte getBlock(int wx, int wy, int wz) {
        if (wz < 0) return 3;
        if (wz > 5) return 0;

        int s = modSlotBul(wx, wy, wz, false);
        if (s >= 0) return modVal[s];

        int zh = zeminYuksekligi(wx, wy);
        if (wz < zh) return 2;
        if (wz == zh) return 1;

        // Ağaç gövdesi (zemin+1 ve zemin+2)
        if (agacGovdesiMi(wx, wy)) {
            if (wz == zh + 1 || wz == zh + 2) return 4;
            if (wz == zh + 3) return 5;
        }

        // 3x3 yaprak tacı (zemin+3)
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                if (dx == 0 && dy == 0) continue;
                int nx = wx + dx;
                int ny = wy + dy;
                if (agacGovdesiMi(nx, ny)) {
                    int nzh = zeminYuksekligi(nx, ny);
                    if (wz == nzh + 3) return 5;
                }
            }
        }
        return 0;
    }

    protected void keyPressed(int keyCode) {
        int action = getGameAction(keyCode);
        if (keyCode == Canvas.KEY_NUM2 || action == Canvas.UP) tIleri = true;
        else if (keyCode == Canvas.KEY_NUM8 || action == Canvas.DOWN) tGeri = true;
        else if (keyCode == Canvas.KEY_NUM4 || action == Canvas.LEFT) tSol = true;
        else if (keyCode == Canvas.KEY_NUM6 || action == Canvas.RIGHT) tSag = true;
        else if (keyCode == Canvas.KEY_STAR || keyCode == Canvas.KEY_NUM1) {
            // Zıpla
            if (velZ == 0) velZ = 220;
        } else if (keyCode == Canvas.KEY_NUM7) {
            seciliBlok--;
            if (seciliBlok < 1) seciliBlok = 5;
        } else if (keyCode == Canvas.KEY_NUM9) {
            seciliBlok++;
            if (seciliBlok > 5) seciliBlok = 1;
        } else if (keyCode == Canvas.KEY_NUM5 || action == Canvas.FIRE) {
            // Blok kır
            if (hedefVar && hedefZ > 0) {
                setBlock(hedefX, hedefY, hedefZ, (byte) 0);
            }
        } else if (keyCode == Canvas.KEY_POUND || keyCode == Canvas.KEY_NUM3) {
            // Blok koy
            if (hedefVar) {
                int px = playerX >> 10;
                int py = playerY >> 10;
                int pz = playerZ >> 10;
                if (!(koyX == px && koyY == py && (koyZ == pz || koyZ == pz + 1))) {
                    setBlock(koyX, koyY, koyZ, (byte) seciliBlok);
                }
            }
        }
    }

    protected void keyReleased(int keyCode) {
        int action = getGameAction(keyCode);
        if (keyCode == Canvas.KEY_NUM2 || action == Canvas.UP) tIleri = false;
        else if (keyCode == Canvas.KEY_NUM8 || action == Canvas.DOWN) tGeri = false;
        else if (keyCode == Canvas.KEY_NUM4 || action == Canvas.LEFT) tSol = false;
        else if (keyCode == Canvas.KEY_NUM6 || action == Canvas.RIGHT) tSag = false;
    }

    public void run() {
        Graphics g = getGraphics();
        while (calisiyor) {
            long t0 = System.currentTimeMillis();
            guncelle();
            ciz(g);
            flushGraphics();

            // Bilerek ~14 FPS (70 ms)
            long gecen = System.currentTimeMillis() - t0;
            if (gecen < 70) {
                try {
                    Thread.sleep(70 - gecen);
                } catch (InterruptedException e) {}
            }
        }
    }

    private void guncelle() {
        if (tSol) angle = (angle - 6) & 255;
        if (tSag) angle = (angle + 6) & 255;

        int moveStep = 140;
        int dx = 0, dy = 0;
        if (tIleri) {
            dx += (cosTab[angle] * moveStep) >> 10;
            dy += (sinTab[angle] * moveStep) >> 10;
        }
        if (tGeri) {
            dx -= (cosTab[angle] * moveStep) >> 10;
            dy -= (sinTab[angle] * moveStep) >> 10;
        }

        int footZ = playerZ >> 10;
        if (dx != 0) {
            int nx = playerX + dx;
            int gx = nx >> 10;
            int gy = playerY >> 10;
            if (getBlock(gx, gy, footZ) == 0 && getBlock(gx, gy, footZ + 1) == 0) {
                playerX = nx;
            } else if (getBlock(gx, gy, footZ + 1) == 0 && getBlock(gx, gy, footZ + 2) == 0) {
                playerX = nx;
                playerZ = (footZ + 1) * FP;
            }
        }
        footZ = playerZ >> 10;
        if (dy != 0) {
            int ny = playerY + dy;
            int gx = playerX >> 10;
            int gy = ny >> 10;
            if (getBlock(gx, gy, footZ) == 0 && getBlock(gx, gy, footZ + 1) == 0) {
                playerY = ny;
            } else if (getBlock(gx, gy, footZ + 1) == 0 && getBlock(gx, gy, footZ + 2) == 0) {
                playerY = ny;
                playerZ = (footZ + 1) * FP;
            }
        }

        // Yerçekimi ve zıplama
        playerZ += velZ;
        velZ -= 45;
        int px = playerX >> 10;
        int py = playerY >> 10;
        int altZ = (playerZ - 1) >> 10;
        if (getBlock(px, py, altZ) != 0) {
            playerZ = (altZ + 1) * FP;
            velZ = 0;
        }
        if (playerZ < FP) {
            playerZ = FP;
            velZ = 0;
        }
    }

    private int renkTonla(int renk, int mesafe, int side) {
        int r = (renk >> 16) & 0xFF;
        int g = (renk >> 8) & 0xFF;
        int b = renk & 0xFF;
        if (side == 1) {
            r = (r * 3) >> 2;
            g = (g * 3) >> 2;
            b = (b * 3) >> 2;
        }
        int sis = mesafe >> 7; // Uzaklaştıkça hafif karart
        r -= sis; g -= sis; b -= sis;
        if (r < 15) r = 15;
        if (g < 15) g = 15;
        if (b < 15) b = 15;
        return (r << 16) | (g << 8) | b;
    }

    private void ciz(Graphics g) {
        int horizon = h / 2;

        // Gökyüzü ve zemin
        g.setColor(0x77CCFF);
        g.fillRect(0, 0, w, horizon);
        g.setColor(0x3B7A2A);
        g.fillRect(0, horizon, w, h - horizon);

        int dirX = cosTab[angle];
        int dirY = sinTab[angle];
        int planeX = -(dirY * 600) >> 10;
        int planeY = (dirX * 600) >> 10;
        int eyeZ = playerZ + 1500; // Göz hizası (~1.5 blok)

        hedefVar = false;

        for (int col = 0; col < COLS; col++) {
            int camX = ((col * 2 - COLS) * FP) / COLS;
            int rDirX = dirX + ((planeX * camX) >> 10);
            int rDirY = dirY + ((planeY * camX) >> 10);

            int mapX = playerX >> 10;
            int mapY = playerY >> 10;

            int deltaDistX = (rDirX == 0) ? 1000000 : Math.abs((FP * FP) / rDirX);
            int deltaDistY = (rDirY == 0) ? 1000000 : Math.abs((FP * FP) / rDirY);

            int stepX, stepY, sideDistX, sideDistY;
            if (rDirX < 0) {
                stepX = -1;
                sideDistX = ((playerX - (mapX << 10)) * deltaDistX) >> 10;
            } else {
                stepX = 1;
                sideDistX = ((((mapX + 1) << 10) - playerX) * deltaDistX) >> 10;
            }
            if (rDirY < 0) {
                stepY = -1;
                sideDistY = ((playerY - (mapY << 10)) * deltaDistY) >> 10;
            } else {
                stepY = 1;
                sideDistY = ((((mapY + 1) << 10) - playerY) * deltaDistY) >> 10;
            }

            int hitCount = 0;
            int prevX = mapX, prevY = mapY;

            // 10 blok mesafeye kadar ışın tara
            for (int step = 0; step < 10; step++) {
                int dist, side;
                prevX = mapX;
                prevY = mapY;
                if (sideDistX < sideDistY) {
                    dist = sideDistX;
                    sideDistX += deltaDistX;
                    mapX += stepX;
                    side = 0;
                } else {
                    dist = sideDistY;
                    sideDistY += deltaDistY;
                    mapY += stepY;
                    side = 1;
                }
                if (dist < 160) dist = 160;

                boolean tamDuvar = true;
                for (int z = 0; z <= 4; z++) {
                    byte tip = getBlock(mapX, mapY, z);
                    if (tip > 0) {
                        if (hitCount < MAX_HITS) {
                            hitDist[hitCount] = dist;
                            hitZ[hitCount] = z;
                            hitTip[hitCount] = tip;
                            hitSide[hitCount] = side;
                            hitX[hitCount] = mapX;
                            hitY[hitCount] = mapY;
                            hitCount++;
                        }
                        // Ortadaki + işaretinin baktığı ilk bloğu yakala (4 blok menzil)
                        if (col == COLS / 2 && !hedefVar && dist < 4500 && z >= 1 && z <= 3) {
                            hedefVar = true;
                            hedefX = mapX;
                            hedefY = mapY;
                            hedefZ = z;
                            koyX = prevX;
                            koyY = prevY;
                            koyZ = z;
                        }
                    } else if (z <= 2) {
                        tamDuvar = false;
                    }
                }
                if (tamDuvar) break;
            }

            // Arkadan öne çiz (3D perspektif şeritleri)
            int sx = col * stripW;
            for (int i = hitCount - 1; i >= 0; i--) {
                int dist = hitDist[i];
                int z = hitZ[i];
                int yTop = horizon - ((((z + 1) << 10) - eyeZ) * 240) / dist;
                int yBot = horizon - (((z << 10) - eyeZ) * 240) / dist;

                if (yTop < 0) yTop = 0;
                if (yBot > h) yBot = h;
                if (yBot > yTop) {
                    int renk = renkTonla(BLOK_RENK[hitTip[i]], dist, hitSide[i]);
                    if (hedefVar && hitX[i] == hedefX && hitY[i] == hedefY && z == hedefZ) {
                        renk = renkTonla(renk + 0x222222, 0, 0);
                    }
                    g.setColor(renk);
                    g.fillRect(sx, yTop, stripW, yBot - yTop);
                }
            }
        }

        // Ekran ortasındaki + nişangahı
        int cx = w / 2;
        int cy = h / 2;
        g.setColor(0xFFFFFF);
        g.fillRect(cx - 5, cy - 1, 11, 2);
        g.fillRect(cx - 1, cy - 5, 2, 11);

        // Sağ altta elde tutulan blok önizlemesi
        g.setColor(BLOK_RENK[seciliBlok]);
        g.fillRect(w - 28, h - 42, 22, 22);
        g.setColor(0x000000);
        g.drawRect(w - 28, h - 42, 22, 22);

        // Üst ve alt bilgi çubuğu
        g.setColor(0x000000);
        g.fillRect(0, 0, w, 20);
        g.setColor(0xFFFFFF);
        g.setFont(kucukFont);
        g.drawString("X:" + (playerX >> 10) + " Y:" + (playerY >> 10), 4, 3, Graphics.TOP | Graphics.LEFT);
        g.drawString(BLOK_AD[seciliBlok] + " (7/9)", w - 4, 3, Graphics.TOP | Graphics.RIGHT);

        g.setColor(0x000000);
        g.fillRect(0, h - 16, w, 16);
        g.setColor(0xDDDDDD);
        g.drawString("5:Kir  #:Koy  *:Zipla", w / 2, h - 14, Graphics.TOP | Graphics.HCENTER);
    }
}
