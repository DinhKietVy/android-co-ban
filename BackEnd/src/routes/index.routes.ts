import aiRoutes from './ai.routes';
import { Application } from 'express';
import userRoutes from './user.routes'
import dataRoutes from './data.routes'
import binRoutes from './bin.routes'
import publicLinkRoutes from './public-link.routes'
import { renderInternalLinkRedirectPage, renderPublicLinkRedirectPage } from '../controllers/public-link.controller';

function routes(app: Application) {
    app.use('/ai', aiRoutes);
    app.use('/api/users', userRoutes);
    app.use('/api/data', dataRoutes);
    app.use('/api/bin', binRoutes);
    app.use('/api/public-link', publicLinkRoutes);
    app.get('/share/internal', renderInternalLinkRedirectPage);
    app.get('/share/:token', renderPublicLinkRedirectPage);
}

export default routes;