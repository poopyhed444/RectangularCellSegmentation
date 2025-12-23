package com.fiji.plugin;

import java.util.*;

/**
 * Advanced cell tracker inspired by TrackMate's Kalman tracker.
 * 
 * Key features (from TrackMate):
 * 1. Kalman filter for motion prediction - predicts where cells will be based on velocity
 * 2. Global optimal assignment using cost matrix (greedy approximation of LAP)
 * 3. Gap closing - reconnects tracks when cells are temporarily lost
 * 4. Feature-based matching - uses area and intensity similarity
 * 5. Track memory with motion extrapolation
 */
public class CellTracker {
    
    private Map<Integer, List<CellData>> cellTracks;  // cellId -> list of CellData across frames
    private Map<Integer, KalmanState> kalmanFilters;  // cellId -> Kalman filter state
    private int nextCellId;
    private double maxTrackingDistance;  // Maximum distance for frame-to-frame linking
    private double maxGapClosingDistance; // Maximum distance for gap closing
    private int maxFrameGap;  // Maximum frames a cell can be missing before track ends
    private double areaWeight;  // Weight for area similarity in cost
    private double intensityWeight;  // Weight for intensity similarity in cost
    
    /**
     * Simple Kalman filter state for motion prediction.
     * Tracks position and velocity, handles occlusions.
     */
    private static class KalmanState {
        double x, y;           // Current position estimate
        double vx, vy;         // Velocity estimate
        int framesLost;        // Number of frames since last observation
        CellData lastCell;     // Last observed cell data
        double lastArea;       // For feature matching
        double lastIntensity;  // For feature matching
        
        KalmanState(CellData cell) {
            this.x = cell.getCenterX();
            this.y = cell.getCenterY();
            this.vx = 0;
            this.vy = 0;
            this.framesLost = 0;
            this.lastCell = cell;
            this.lastArea = cell.getArea();
            this.lastIntensity = cell.getMeanIntensity();
        }
        
        // Predict next position based on velocity
        double[] predict() {
            return new double[] { x + vx, y + vy };
        }
        
        // Update with new observation
        void update(CellData cell) {
            double newX = cell.getCenterX();
            double newY = cell.getCenterY();
            
            // Update velocity estimate (smoothed)
            if (framesLost == 0) {
                // Normal update - smooth velocity
                double newVx = newX - x;
                double newVy = newY - y;
                vx = 0.7 * vx + 0.3 * newVx;  // Smoothed velocity
                vy = 0.7 * vy + 0.3 * newVy;
            } else {
                // Recovering from gap - estimate velocity over gap
                double dt = framesLost + 1;
                vx = (newX - x) / dt;
                vy = (newY - y) / dt;
            }
            
            // Update position
            x = newX;
            y = newY;
            framesLost = 0;
            lastCell = cell;
            lastArea = cell.getArea();
            lastIntensity = cell.getMeanIntensity();
        }
        
        // Handle occlusion (no observation) - use prediction
        void handleOcclusion() {
            // Move to predicted position
            x += vx;
            y += vy;
            // Reduce velocity confidence over time
            vx *= 0.9;
            vy *= 0.9;
            framesLost++;
        }
    }
    
    public CellTracker() {
        this.cellTracks = new HashMap<>();
        this.kalmanFilters = new HashMap<>();
        this.nextCellId = 1;
        this.maxTrackingDistance = 50.0;
        this.maxGapClosingDistance = 100.0;
        this.maxFrameGap = 5;
        this.areaWeight = 0.3;
        this.intensityWeight = 0.2;
    }
    
    public CellTracker(double maxTrackingDistance) {
        this();
        this.maxTrackingDistance = maxTrackingDistance;
        this.maxGapClosingDistance = maxTrackingDistance * 2.5;
    }
    
    public void setGapClosingParameters(int maxFrameGap, double maxGapClosingDistance) {
        this.maxFrameGap = maxFrameGap;
        this.maxGapClosingDistance = maxGapClosingDistance;
    }
    
    /**
     * Process cells detected in a new frame using Kalman prediction.
     */
    public List<CellData> trackCells(List<CellData> frameCells, int frameNumber) {
        List<CellData> trackedCells = new ArrayList<>();
        
        // First frame - initialize all tracks
        if (frameNumber == 1 || kalmanFilters.isEmpty()) {
            for (CellData cell : frameCells) {
                createNewTrack(cell);
                trackedCells.add(cell);
            }
            return trackedCells;
        }
        
        // Predict positions for all active tracks
        Map<Integer, double[]> predictions = new HashMap<>();
        List<Integer> activeTrackIds = new ArrayList<>();
        
        for (Map.Entry<Integer, KalmanState> entry : kalmanFilters.entrySet()) {
            int trackId = entry.getKey();
            KalmanState kf = entry.getValue();
            
            // Skip tracks that have been lost too long
            if (kf.framesLost >= maxFrameGap) {
                continue;
            }
            
            predictions.put(trackId, kf.predict());
            activeTrackIds.add(trackId);
        }
        
        if (frameCells.isEmpty()) {
            // No cells detected - all tracks lost this frame
            for (Integer trackId : activeTrackIds) {
                kalmanFilters.get(trackId).handleOcclusion();
            }
            return trackedCells;
        }
        
        if (activeTrackIds.isEmpty()) {
            // No active tracks - create new ones
            for (CellData cell : frameCells) {
                createNewTrack(cell);
                trackedCells.add(cell);
            }
            return trackedCells;
        }
        
        // Build cost matrix using PREDICTED positions (key difference from before)
        int nCells = frameCells.size();
        int nTracks = activeTrackIds.size();
        double[][] costMatrix = new double[nCells][nTracks];
        double BLOCKING_VALUE = Double.MAX_VALUE / 2;
        
        for (int i = 0; i < nCells; i++) {
            CellData currentCell = frameCells.get(i);
            for (int j = 0; j < nTracks; j++) {
                int trackId = activeTrackIds.get(j);
                KalmanState kf = kalmanFilters.get(trackId);
                double[] predicted = predictions.get(trackId);
                
                // Distance to PREDICTED position (not last position)
                double dx = currentCell.getCenterX() - predicted[0];
                double dy = currentCell.getCenterY() - predicted[1];
                double distance = Math.sqrt(dx * dx + dy * dy);
                
                // Determine max allowed distance based on gap
                double maxDist = (kf.framesLost == 0) ? maxTrackingDistance : 
                                 maxGapClosingDistance * (1 + kf.framesLost * 0.3);
                
                if (distance > maxDist) {
                    costMatrix[i][j] = BLOCKING_VALUE;
                } else {
                    costMatrix[i][j] = calculateLinkingCost(currentCell, kf, distance);
                }
            }
        }
        
        // Solve assignment
        int[] assignments = solveAssignmentGreedy(costMatrix, BLOCKING_VALUE);
        
        Set<Integer> assignedTracks = new HashSet<>();
        
        // Process assignments
        for (int i = 0; i < nCells; i++) {
            CellData currentCell = frameCells.get(i);
            int assignedTrackIdx = assignments[i];
            
            if (assignedTrackIdx >= 0 && assignedTrackIdx < nTracks) {
                int trackId = activeTrackIds.get(assignedTrackIdx);
                
                if (!assignedTracks.contains(trackId)) {
                    // Assign to existing track
                    currentCell.setCellId(trackId);
                    currentCell.setLabel(trackId);
                    cellTracks.get(trackId).add(currentCell);
                    kalmanFilters.get(trackId).update(currentCell);
                    assignedTracks.add(trackId);
                } else {
                    createNewTrack(currentCell);
                }
            } else {
                createNewTrack(currentCell);
            }
            
            trackedCells.add(currentCell);
        }
        
        // Handle unassigned tracks (occlusion)
        for (Integer trackId : activeTrackIds) {
            if (!assignedTracks.contains(trackId)) {
                kalmanFilters.get(trackId).handleOcclusion();
            }
        }
        
        // Clean up old tracks
        cleanupOldTracks();
        
        return trackedCells;
    }
    
    private void createNewTrack(CellData cell) {
        cell.setCellId(nextCellId);
        cell.setLabel(nextCellId);
        cellTracks.put(nextCellId, new ArrayList<>());
        cellTracks.get(nextCellId).add(cell);
        kalmanFilters.put(nextCellId, new KalmanState(cell));
        nextCellId++;
    }
    
    private void cleanupOldTracks() {
        List<Integer> toRemove = new ArrayList<>();
        for (Map.Entry<Integer, KalmanState> entry : kalmanFilters.entrySet()) {
            if (entry.getValue().framesLost > maxFrameGap) {
                toRemove.add(entry.getKey());
            }
        }
        for (Integer trackId : toRemove) {
            kalmanFilters.remove(trackId);
        }
    }
    
    /**
     * Calculate linking cost using Kalman state.
     * Cost = distance^2 * (1 + gap penalty) * (1 + feature penalties)
     */
    private double calculateLinkingCost(CellData current, KalmanState kf, double distance) {
        // Base cost is squared distance (like TrackMate)
        double cost = distance * distance;
        
        // Penalty for gaps (prefer continuous tracks)
        cost *= (1.0 + kf.framesLost * 0.3);
        
        // Feature-based penalties
        double featurePenalty = 1.0;
        
        // Area similarity
        if (current.getArea() > 0 && kf.lastArea > 0) {
            double areaDiff = Math.abs(current.getArea() - kf.lastArea) / 
                             Math.max(current.getArea(), kf.lastArea);
            featurePenalty += areaWeight * areaDiff;
        }
        
        // Intensity similarity
        if (current.getMeanIntensity() > 0 && kf.lastIntensity > 0) {
            double intensityDiff = Math.abs(current.getMeanIntensity() - kf.lastIntensity) / 
                                   Math.max(current.getMeanIntensity(), kf.lastIntensity);
            featurePenalty += intensityWeight * intensityDiff;
        }
        
        return cost * featurePenalty;
    }
    
    /**
     * Greedy assignment (approximation of Hungarian algorithm).
     */
    private int[] solveAssignmentGreedy(double[][] costMatrix, double blockingValue) {
        int nCells = costMatrix.length;
        int nTracks = costMatrix[0].length;
        
        int[] assignments = new int[nCells];
        Arrays.fill(assignments, -1);
        
        boolean[] trackAssigned = new boolean[nTracks];
        
        // Create list of all possible assignments
        List<int[]> allLinks = new ArrayList<>();
        for (int i = 0; i < nCells; i++) {
            for (int j = 0; j < nTracks; j++) {
                if (costMatrix[i][j] < blockingValue) {
                    allLinks.add(new int[]{i, j});
                }
            }
        }
        
        // Sort by cost (ascending)
        allLinks.sort((a, b) -> Double.compare(costMatrix[a[0]][a[1]], costMatrix[b[0]][b[1]]));
        
        // Greedily assign best matches
        for (int[] link : allLinks) {
            int cellIdx = link[0];
            int trackIdx = link[1];
            
            if (assignments[cellIdx] == -1 && !trackAssigned[trackIdx]) {
                assignments[cellIdx] = trackIdx;
                trackAssigned[trackIdx] = true;
            }
        }
        
        return assignments;
    }
    
    public Set<Integer> getCellIds() {
        return cellTracks.keySet();
    }
    
    public List<CellData> getCellTrack(int cellId) {
        return cellTracks.getOrDefault(cellId, new ArrayList<>());
    }
    
    public Map<Integer, List<CellData>> getAllTracks() {
        return cellTracks;
    }
    
    public int getTotalCellCount() {
        return cellTracks.size();
    }
    
    public void setMaxTrackingDistance(double distance) {
        this.maxTrackingDistance = distance;
        this.maxGapClosingDistance = distance * 2.5;
    }
    
    public void setFeatureWeights(double areaWeight, double intensityWeight) {
        this.areaWeight = areaWeight;
        this.intensityWeight = intensityWeight;
    }
}
